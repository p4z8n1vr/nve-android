package com.p4z8n1vr.nve

import java.io.*
import java.util.ArrayDeque
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** RPF7 reader; edited NG archives are written OPEN when file payloads are plain. */
internal class Rpf(file: File, private val ngKeys: () -> NgKeys? = { null },
                   private val archiveName: String = file.name) : Closeable {
    companion object {
        const val MAGIC = 0x52504637L; const val OPEN = 0x4e45504fL; const val DIR = 0x7fffff00L
        const val LIMIT = 0x7fffffL * 512; const val MAX_TOC = 32 * 1024 * 1024
        fun align(n: Long) = (n + 511) and -512L
        fun u(b: ByteArray, p: Int, n: Int): Long = (0 until n).fold(0L) { v, i -> v or ((b[p+i].toLong() and 255) shl (8*i)) }
        fun put(b: ByteArray, p: Int, v: Long, n: Int) { repeat(n) { b[p+it] = (v ushr (8*it)).toByte() } }
        fun read(f: RandomAccessFile, pos: Long, n: Int) = ByteArray(n).also { f.seek(pos); f.readFully(it) }
        fun copy(f: RandomAccessFile, pos: Long, size: Long, write: (ByteArray, Int) -> Unit) {
            f.seek(pos); var left = size; val b = ByteArray(256*1024)
            while (left > 0) { val n = minOf(left, b.size.toLong()).toInt(); f.readFully(b,0,n); write(b,n); left -= n }
        }
        fun resourceSize(flags: Long): Long {
            val shifts = intArrayOf(27,26,25,24,17,11,7,5,4); val masks = intArrayOf(1,1,1,1,127,63,15,3,1)
            return shifts.indices.sumOf { ((flags shr shifts[it]) and masks[it].toLong()) shl it } * (512L shl (flags and 15).toInt())
        }
        private fun inflate(stream: InputStream, packed: Long, expected: Long, out: OutputStream?) {
            val inf = Inflater(true)
            try { InflaterInputStream(stream,inf).use { z ->
                val b = ByteArray(65536); var total=0L
                while (true) { val n=z.read(b); if(n<0) break; total+=n; verify(total<=expected,"DEFLATE size overflow"); out?.write(b,0,n) }
                verify(total==expected && inf.finished() && inf.bytesRead==packed,"Invalid DEFLATE payload")
            } } finally { inf.end() }
        }
        const val EXTENDED_RESOURCE_SIZE = 0xffffffL

        // RPF7 resource entries use a 24-bit size. For larger resources,
        // the TOC contains the sentinel and four header bytes carry the
        // actual stored length. The authoritative page flags stay in the TOC.
        fun storedResourceHeader(header: ByteArray, size: Long): ByteArray {
            verify(header.size == 16 && size in 17L..0xffffffffL,"Invalid resource header or size")
            if (size < EXTENDED_RESOURCE_SIZE) return header
            return header.copyOf().apply {
                this[7] = size.toByte()
                this[14] = (size ushr 8).toByte()
                this[5] = (size ushr 16).toByte()
                this[2] = (size ushr 24).toByte()
            }
        }

        fun extendedResourceSize(header: ByteArray): Long =
            u(header,7,1) or (u(header,14,1) shl 8) or
                (u(header,5,1) shl 16) or (u(header,2,1) shl 24)

        // A complete RPF replacement does not need a readable child TOC.
        // Keep AES/NG archives byte-for-byte intact; never use this path to
        // edit an encrypted archive. OPEN/NONE still receive full validation.
        fun validateArchivePayload(source: File, target: String, log: (String) -> Unit, storedName: String) {
            val encryption = RandomAccessFile(source, "r").use { f ->
                verify(f.length() >= 16, "Truncated embedded RPF7: $source")
                val h = read(f, 0, 16)
                verify(u(h, 0, 4) == MAGIC, "Not RPF7: $source")
                val count = u(h, 4, 4)
                val names = u(h, 8, 4)
                val toc = 16L + count * 16L + names
                verify(count > 0 && names > 0 && toc <= f.length() && toc <= MAX_TOC,
                    "Invalid embedded RPF7 TOC bounds: $source")
                u(h, 12, 4)
            }
            when (encryption) {
                OPEN, 0L -> Rpf(source).use { }
                0x0ffffff9L, 0x0fefffffL -> {
                    if (encryption == 0x0fefffffL) {
                        verify(source.name == storedName,
                            "Cannot rename an opaque NG archive: $source -> $target")
                    }
                    val mode = if (encryption == 0x0ffffff9L) "AES" else "NG"
                    log("WARN opaque $mode RPF7 import: $target (TOC not decrypted; runtime unverified)")
                }
                else -> throw IOException("Unsupported embedded RPF7 encryption 0x${encryption.toString(16)}: $source")
            }
        }

        fun resource(source: File): Pair<Long,Long> = RandomAccessFile(source,"r").use { f ->
            verify(f.length() in 17L..LIMIT,"Unsupported RSC7 stored size (${f.length()} bytes): $source")
            val h=read(f,0,16); val a=u(h,8,4); val b=u(h,12,4)
            verify(u(h,0,4)==0x37435352L && u(h,4,4)==((a ushr 28 shl 4) or (b ushr 28)),"RSC7 version/flags mismatch: $source")
            val expected=resourceSize(a)+resourceSize(b)
            verify(resourceSize(a)>0 && expected<=512L*1024*1024,"Invalid RSC7 pages")
            source.inputStream().use { s -> verify(s.skip(16)==16L,"Truncated RSC7 header"); inflate(s,f.length()-16,expected,null) }
            a to b
        }
    }
    class Entry(var name:String,val dir:Boolean) {
        var resource=false; var offset=0L; var stored=0L; var packed=0L; var a=0L; var b=0L; var first=0; var count=0
        val children=linkedMapOf<String,Entry>(); var payload:File?=null
    }
    val input=RandomAccessFile(file,"r"); val length=input.length(); val encryption:Long; val sourceEncryption:Long; val root:Entry
    init {
        try {
            val h=read(input,0,16); verify(u(h,0,4)==MAGIC,"Not RPF7: $file")
            val cnt=u(h,4,4); val namesLen=u(h,8,4); sourceEncryption=u(h,12,4)
            val toc=16+cnt*16+namesLen; verify(cnt>0 && namesLen>0 && toc<=length && toc<=MAX_TOC,"Invalid RPF TOC")
            verify(sourceEncryption==OPEN || sourceEncryption==0L || sourceEncryption==NgKeys.MODE,
                "Encrypted/unsupported TOC: $archiveName (0x${sourceEncryption.toString(16)})")
            encryption=if(sourceEncryption==NgKeys.MODE) OPEN else sourceEncryption
            val t=read(input,16,(cnt*16).toInt()); val names=read(input,16+cnt*16,namesLen.toInt())
            if(sourceEncryption==NgKeys.MODE) {
                val material=ngKeys() ?: throw IOException("Fuzzy library required: place libgtav.so in NVE-Android/lib/ ($archiveName)")
                material.decrypt(t,archiveName,length)
                material.decrypt(names,archiveName,length)
                verify(u(t,4,4)==DIR,"NG TOC decryption failed: $archiveName (wrong keys or archive identity)")
            }
            val entries=Array(cnt.toInt()) { i ->
                val p=i*16; val d=u(t,p+4,4)==DIR; val no=u(t,p,if(d)4 else 2)
                verify(no<names.size,"Name offset out of range"); var end=no.toInt(); while(end<names.size && names[end]!=0.toByte())end++
                verify(end<names.size,"Unterminated name"); val name=String(names,no.toInt(),end-no.toInt(),Charsets.UTF_8)
                verify('\uFFFD' !in name && (i==0 || (name.isNotEmpty() && name!="." && name!=".." && '/' !in name && '\\' !in name && name.none(Char::isISOControl))),"Invalid RPF name")
                Entry(name,d).apply {
                    if(d){ val f=u(t,p+8,4); val c=u(t,p+12,4); verify(f<=cnt && c<=cnt-f,"Directory range"); first=f.toInt();count=c.toInt() }
                    else { val off=u(t,p+5,3); resource=(off and 0x800000)!=0L;offset=(off and 0x7fffff)*512;packed=u(t,p+2,3);a=u(t,p+8,4);b=u(t,p+12,4);stored=if(resource||packed!=0L)packed else a
                        if(resource && packed==EXTENDED_RESOURCE_SIZE){
                            verify(offset>=align(toc) && offset<=length-16,"Extended resource header out of bounds: $name")
                            stored=extendedResourceSize(read(input,offset,16))
                            verify(stored>=EXTENDED_RESOURCE_SIZE,"Invalid large resource: $name")
                        }
                        verify(offset<=length && stored<=length-offset && (stored==0L || offset>=align(toc)),"Entry out of bounds: $name")
                    }
                }
            }
            root=entries[0];verify(root.dir,"Missing root directory");val seen=BooleanArray(entries.size);seen[0]=true
            val q=ArrayDeque<Entry>();q.add(root);var visited=1
            while(q.isNotEmpty()){val e=q.remove();for(j in e.first until e.first+e.count){val c=entries[j];verify(!seen[j] && e.children.putIfAbsent(key(c.name),c)==null,"Duplicate/cyclic entry");seen[j]=true;visited++;if(c.dir)q.add(c)}}
            verify(visited==entries.size,"Unreachable entries")
            if(sourceEncryption==NgKeys.MODE) {
                // Do not silently relabel encrypted file payloads as plain.
                val encrypted=entries.firstOrNull { !it.dir &&
                    ((!it.resource && it.b!=0L) || (it.resource && it.name.endsWith(".ysc",true))) }
                verify(encrypted==null,"NG encrypted file payload not supported: $archiveName/${encrypted?.name}")
                // Fuzzy may use non-RSC7 internal resource headers. The TOC
                // flags are authoritative. Validate the stream after 16 bytes
                // before preserving it in an OPEN archive.
                for (e in entries) if (e.resource) {
                    verify(e.stored>=17,"Truncated NG resource: $archiveName/${e.name}")
                    val expected=resourceSize(e.a)+resourceSize(e.b)
                    verify(resourceSize(e.a)>0 && expected<=512L*1024*1024,
                        "Unsupported NG resource pages: $archiveName/${e.name}")
                    input.seek(e.offset+16)
                    val bounded=object:InputStream(){
                        var left=e.stored-16
                        override fun read():Int { if(left==0L)return -1; val b=input.read(); if(b<0)throw EOFException();left--;return b }
                        override fun read(b:ByteArray,off:Int,len:Int):Int { if(len==0)return 0;if(left==0L)return -1; val n=input.read(b,off,minOf(left,len.toLong()).toInt());if(n<0)throw EOFException();left-=n;return n }
                    }
                    try { inflate(bounded,e.stored-16,expected,null) }
                    catch(ex:IOException){throw IOException("NG resource payload not plain: $archiveName/${e.name}: ${ex.message}",ex)}
                }
            }
        } catch(e:Exception){input.close();throw e}
    }
    /** Rename exact directory components, without touching files or their payloads.
     * Validate every collision before mutating the archive tree. */
    fun renamePlatformDirectories(log: (String) -> Unit): Int {
        data class Rename(val parent: Entry, val entry: Entry, val path: String)
        val queue = ArrayDeque<Pair<Entry, String>>()
        val changes = mutableListOf<Rename>()
        queue.add(root to "")
        while (queue.isNotEmpty()) {
            val (parent, prefix) = queue.removeFirst()
            val x64 = parent.children["x64"]
            if (x64 != null && x64.dir) {
                verify("android" !in parent.children, "Platform directory collision: ${prefix}x64 and ${prefix}android")
                changes.add(Rename(parent, x64, "${prefix}x64"))
            }
            for (child in parent.children.values) {
                if (child.dir) queue.add(child to "$prefix${child.name}/")
            }
        }
        for ((parent, entry, path) in changes) {
            parent.children.remove("x64")
            entry.name = "android"
            parent.children["android"] = entry
            log("RENAME DIR $path -> ${path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }}android")
        }
        return changes.size
    }
    fun find(path:String):Entry? { var e=root;for(s in path.split('/')){if(!e.dir)return null;e=e.children[key(s)]?:return null};return e }
    private fun parent(path:String):Entry {var e=root;for(n in safePath(path).split('/').dropLast(1)){e=e.children.getOrPut(key(n)){Entry(n,true)};verify(e.dir,"File blocks directory: $path")};return e}
    // Decode only bounded original compatibility XML/META payloads.
    // Normal extraction remains strict; unrelated encrypted entries stay opaque.
    fun extractCompatibilityBinary(entry: Entry, decoded: File, log: (String) -> Unit) {
        verify(!entry.dir && !entry.resource && entry.payload == null,
            "Expected original binary entry: ${entry.name}")
        val limit = 4L * 1024 * 1024
        verify(entry.a in 1L..limit && entry.stored in 1L..limit,
            "Compatibility binary size out of bounds: ${entry.name}")
        verify(!decoded.exists(), "Compatibility output already exists")
        val bytes = read(input, entry.offset, entry.stored.toInt())
        when (entry.b) {
            0L -> Unit
            NgKeys.MODE -> {
                verify(entry.packed != 0L, "Unexpected uncompressed NG binary: ${entry.name}")
                val material = ngKeys() ?: throw IOException("Fuzzy library required for NG compatibility binary: ${entry.name}")
                material.decrypt(bytes, entry.name, entry.a)
            }
            else -> throw IOException("Unsupported binary encryption 0x${entry.b.toString(16)}: ${entry.name}")
        }
        try {
            decoded.outputStream().buffered().use { out ->
                if (entry.packed == 0L) {
                    verify(bytes.size.toLong() == entry.a, "Binary size mismatch")
                    out.write(bytes)
                } else inflate(bytes.inputStream(), entry.stored, entry.a, out)
            }
            if (entry.b == NgKeys.MODE) log("NG BINARY DECRYPTED: ${entry.name}")
        } catch (ex: Exception) { decoded.delete(); throw ex }
    }
    fun extract(entry:Entry?,output:File){val e=entry?:throw IOException("Missing binary entry");verify(!e.dir&&!e.resource&&e.b==0L,"Expected plain binary entry: ${e.name}")
        output.outputStream().buffered().use { out ->
            val payload=e.payload
            if(payload!=null) payload.inputStream().use{it.copyTo(out)}
            else if(e.packed==0L)copy(input,e.offset,e.stored){b,n->out.write(b,0,n)}
            else {verify(e.a<=LIMIT,"Expanded entry too large");input.seek(e.offset)
                val bounded=object:InputStream(){var left=e.stored;override fun read():Int{if(left==0L)return -1;val v=input.read();if(v<0)throw EOFException();left--;return v};override fun read(b:ByteArray,off:Int,len:Int):Int{if(len==0)return 0;if(left==0L)return -1;val n=input.read(b,off,minOf(left,len.toLong()).toInt());if(n<0)throw EOFException();left-=n;return n}}
                inflate(bounded,e.stored,e.a,out)
            }
        }
    }
    fun add(target:String,source:File,allowResources:Boolean,log:(String)->Unit){
        val p=parent(target);val name=target.substringAfterLast('/');val old=p.children[key(name)];verify(old==null || !old.dir,"Cannot replace directory: $target")
        val e=Entry(old?.name?:name,false);e.payload=source;e.stored=source.length();verify(source.isFile && e.stored<=0xffffffffL,"Invalid payload: $source")
        val magic=if(e.stored>=4)RandomAccessFile(source,"r").use{u(read(it,0,4),0,4)}else 0L
        if(magic==0x37435352L){verify(allowResources,"RSC7 import requires acknowledgment: $target");verify(old==null||old.resource,"Resource cannot overwrite binary: $target");val(a,b)=resource(source);e.resource=true;e.packed=minOf(e.stored,EXTENDED_RESOURCE_SIZE);e.a=a;e.b=b
            if(e.stored>=EXTENDED_RESOURCE_SIZE)log("EXTENDED RSC7 $target (${e.stored} bytes)")
            if(old!=null){verify(((old.a ushr 28 shl 4) or (old.b ushr 28))==((a ushr 28 shl 4) or (b ushr 28)),"Resource version mismatch: $target");if(old.a!=a||old.b!=b)log("WARN resource flags differ: $target")}
        }else{verify(old==null||!old.resource,"Missing RSC7 header: $target");if(name.endsWith(".rpf",true))validateArchivePayload(source,target,log,e.name);verify(!Regex(".*\\.(ytd|ydd|ypt|ydr|yft)",RegexOption.IGNORE_CASE).matches(name),"Expected RSC7: $target");e.a=e.stored}
        p.children[key(name)]=e;log("${if(old==null)"ADD" else "REPLACE"} $target")
    }
    fun write(output:File){
        verify(!output.exists(),"Output exists: $output");val flat=mutableListOf(root);var index=0
        while(index<flat.size){val e=flat[index++];if(e.dir){e.first=if(e.children.isEmpty())0 else flat.size;e.count=e.children.size;flat.addAll(e.children.values.sortedBy{key(it.name)})}}
        verify(flat.size*16L<=MAX_TOC,"TOC entry limit");val names=ByteArrayOutputStream();val offsets=mutableMapOf<String,Int>();val table=ByteArray(flat.size*16)
        flat.forEachIndexed{i,e->val p=i*16;val no=offsets.getOrPut(e.name){names.size().also{names.write(e.name.toByteArray());names.write(0)}};verify(e.dir||no<=65535,"Name table exceeds 16-bit offset");put(table,p,no.toLong(),if(e.dir)4 else 2)
            if(e.dir){put(table,p+4,DIR,4);put(table,p+8,e.first.toLong(),4);put(table,p+12,e.count.toLong(),4)}else{put(table,p+2,e.packed,3);put(table,p+8,e.a,4);put(table,p+12,e.b,4)}}
        while(names.size() and 15!=0)names.write(0);verify(16L+table.size+names.size()<=MAX_TOC,"TOC too large")
        var cursor=align(16L+table.size+names.size());val dest=LongArray(flat.size)
        flat.forEachIndexed{i,e->if(!e.dir){verify(cursor<LIMIT && e.stored<=LIMIT-cursor,"RPF7 offset limit (~4 GiB)");dest[i]=cursor;put(table,i*16+5,cursor/512 or if(e.resource)0x800000L else 0L,3);cursor=align(cursor+e.stored)}}
        try { RandomAccessFile(output,"rw").use { out ->
            val h=ByteArray(16);put(h,0,MAGIC,4);put(h,4,flat.size.toLong(),4);put(h,8,names.size().toLong(),4);put(h,12,encryption,4);out.write(h);out.write(table);out.write(names.toByteArray())
            flat.forEachIndexed{i,e->if(!e.dir){out.seek(dest[i]);val payload=e.payload;if(payload!=null)RandomAccessFile(payload,"r").use{src->verify(src.length()==e.stored,"Payload changed");if(e.resource && e.packed==EXTENDED_RESOURCE_SIZE){
                    out.write(storedResourceHeader(read(src,0,16),e.stored))
                    copy(src,16,e.stored-16){b,n->out.write(b,0,n)}
                }else copy(src,0,e.stored){b,n->out.write(b,0,n)}}else copy(input,e.offset,e.stored){b,n->out.write(b,0,n)}}};out.setLength(cursor);out.fd.sync()
        };Rpf(output).use{r->verify(r.length==cursor,"Output size mismatch");verifyTree(root,r.root,r)} }catch(e:Exception){output.delete();throw e}
    }
    private fun verifyTree(a:Entry,b:Entry,result:Rpf){verify(a.dir==b.dir && a.name==b.name,"Output entry mismatch");if(a.dir){verify(a.children.keys==b.children.keys,"Output directory mismatch");a.children.forEach{(k,v)->verifyTree(v,b.children.getValue(k),result)};return}
        verify(a.resource==b.resource&&a.packed==b.packed&&a.stored==b.stored&&a.a==b.a&&a.b==b.b,"Output metadata mismatch: ${a.name}")
        if(sourceEncryption==NgKeys.MODE && a.payload==null) {
            val expected=ByteArray(65536); val actual=ByteArray(65536)
            input.seek(a.offset); result.input.seek(b.offset); var left=a.stored
            while(left>0) {
                val n=minOf(left,expected.size.toLong()).toInt()
                input.readFully(expected,0,n); result.input.readFully(actual,0,n)
                verify((0 until n).all { expected[it]==actual[it] },"Unchanged NG payload mismatch: ${a.name}")
                left-=n
            }
        }
        a.payload?.let { payload ->
            RandomAccessFile(payload,"r").use { src ->
                verify(src.length()==a.stored,"Payload size changed: ${a.name}")
                var left=a.stored
                result.input.seek(b.offset)
                if(a.resource && a.packed==EXTENDED_RESOURCE_SIZE){
                    val expected=storedResourceHeader(read(src,0,16),a.stored)
                    val actual=ByteArray(16);result.input.readFully(actual)
                    verify(expected.contentEquals(actual) && extendedResourceSize(actual)==a.stored,
                        "Extended RSC7 header mismatch: ${a.name}")
                    left-=16
                }
                val x=ByteArray(65536);val y=ByteArray(65536)
                while(left>0){
                    val n=minOf(left,x.size.toLong()).toInt()
                    src.readFully(x,0,n);result.input.readFully(y,0,n)
                    verify((0 until n).all{x[it]==y[it]},"Output payload mismatch: ${a.name}")
                    left-=n
                }
            }
        }
    }
    override fun close(){input.close()}
}
