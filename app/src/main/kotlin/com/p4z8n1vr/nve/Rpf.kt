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
        fun read(f: RandomAccessFile, pos: Long, n: Int) = ByteArray(n).also { f.seek(pos); f.readFully(it) }
        fun resourceSize(flags: Long) = NativeArchive.metadata(3, ByteArray(16), flags)[0]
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
        fun storedResourceHeader(header: ByteArray, size: Long) =
            header.copyOf().also { NativeArchive.metadata(5, it, size) }

        fun extendedResourceSize(header: ByteArray) = NativeArchive.metadata(4, header)[0]

        // A complete RPF replacement does not need a readable child TOC.
        // Keep AES/NG archives byte-for-byte intact; never use this path to
        // edit an encrypted archive. OPEN/NONE still receive full validation.
        fun validateArchivePayload(source: File, target: String, log: (String) -> Unit, storedName: String) {
            val encryption = RandomAccessFile(source, "r").use { f ->
                verify(f.length() >= 16, "Truncated embedded RPF7: $source")
                NativeArchive.metadata(0, read(f, 0, 16), f.length())[2]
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
            val fields = NativeArchive.metadata(6, read(f, 0, 16))
            NativeArchive.inflate(f, 16L, f.length() - 16, fields[2])
            fields[0] to fields[1]
        }
    }
    class Entry(var name:String,val dir:Boolean) {
        var resource=false; var offset=0L; var stored=0L; var packed=0L; var a=0L; var b=0L; var first=0; var count=0
        val children=linkedMapOf<String,Entry>(); var payload:File?=null
    }
    val input=RandomAccessFile(file,"r"); val length=input.length(); val encryption:Long; val sourceEncryption:Long; val root:Entry
    init {
        try {
            val header = NativeArchive.metadata(0, read(input, 0, 16), length)
            val cnt = header[0]
            val namesLen = header[1]
            sourceEncryption = header[2]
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
            val rows = NativeArchive.metadata(1, t, namesLen, length, LongArray(cnt.toInt() * 7 + 1))
            val entries=Array(cnt.toInt()) { i ->
                val p = i * 7
                val d = rows[p+1] == 1L
                val no = rows[p]
                verify(no<names.size,"Name offset out of range"); var end=no.toInt(); while(end<names.size && names[end]!=0.toByte())end++
                verify(end<names.size,"Unterminated name"); val name=String(names,no.toInt(),end-no.toInt(),Charsets.UTF_8)
                verify('\uFFFD' !in name && (i==0 || (name.isNotEmpty() && name!="." && name!=".." && '/' !in name && '\\' !in name && name.none(Char::isISOControl))),"Invalid RPF name")
                Entry(name,d).apply {
                    if (d) {
                        first = rows[p+4].toInt()
                        count = rows[p+5].toInt()
                    } else {
                        resource = rows[p+1] == 2L
                        offset = rows[p+2]
                        packed = rows[p+3]
                        a = rows[p+4]
                        b = rows[p+5]
                        stored = rows[p+6]
                        if (resource && packed == EXTENDED_RESOURCE_SIZE) {
                            stored = extendedResourceSize(read(input, offset, 16))
                            verify(stored >= EXTENDED_RESOURCE_SIZE && stored <= length - offset,
                                "Invalid extended resource: $name")
                        }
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
                    try { NativeArchive.inflate(input, e.offset + 16, e.stored - 16, expected) }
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
        RandomAccessFile(output, "rw").use { out ->
            out.setLength(0)
            val payload = e.payload
            if (payload != null) {
                RandomAccessFile(payload, "r").use { src ->
                    verify(src.length() == e.stored, "Payload changed: ${e.name}")
                    NativeArchive.copy(src, 0L, out, 0L, e.stored)
                }
            } else if (e.packed == 0L) {
                NativeArchive.copy(input, e.offset, out, 0L, e.stored)
            } else {
                verify(e.a <= LIMIT, "Expanded entry too large")
                NativeArchive.inflate(input, e.offset, e.stored, e.a, out)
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
        verify(16L + flat.size * 16L <= MAX_TOC, "TOC entry limit")
        val names = ByteArrayOutputStream()
        val offsets = mutableMapOf<String, Int>()
        val rows = LongArray(flat.size * 7 + 1)
        flat.forEachIndexed { i, e ->
            val p = i * 7
            rows[p] = offsets.getOrPut(e.name) {
                names.size().also { names.write(e.name.toByteArray()); names.write(0) }
            }.toLong()
            rows[p+1] = when { e.dir -> 1L; e.resource -> 2L; else -> 0L }
            rows[p+3] = e.packed
            rows[p+4] = if (e.dir) e.first.toLong() else e.a
            rows[p+5] = if (e.dir) e.count.toLong() else e.b
            rows[p+6] = e.stored
        }
        while ((names.size() and 15) != 0) names.write(0)
        val table = ByteArray(16 + flat.size * 16)
        NativeArchive.metadata(2, table, names.size().toLong(), encryption, rows)
        val cursor = rows.last()
        try { RandomAccessFile(output,"rw").use { out ->
            out.write(table)
            out.write(names.toByteArray())
            flat.forEachIndexed { i, e ->
                if (e.dir) return@forEachIndexed
                val payload = e.payload
                if (payload == null) {
                    NativeArchive.copy(input, e.offset, out, rows[i * 7 + 2], e.stored)
                } else RandomAccessFile(payload, "r").use { src ->
                    verify(src.length() == e.stored, "Payload changed")
                    val skip = if (e.resource && e.packed == EXTENDED_RESOURCE_SIZE) {
                        out.seek(rows[i * 7 + 2])
                        out.write(storedResourceHeader(read(src, 0, 16), e.stored))
                        16L
                    } else 0L
                    NativeArchive.copy(src, skip, out, rows[i * 7 + 2] + skip, e.stored - skip)
                }
            }
            out.setLength(cursor)
            out.fd.sync()
        };Rpf(output).use{r->verify(r.length==cursor,"Output size mismatch");verifyTree(root,r.root,r)} }catch(e:Exception){output.delete();throw e}
    }
    private fun verifyTree(a:Entry,b:Entry,result:Rpf){verify(a.dir==b.dir && a.name==b.name,"Output entry mismatch");if(a.dir){verify(a.children.keys==b.children.keys,"Output directory mismatch");a.children.forEach{(k,v)->verifyTree(v,b.children.getValue(k),result)};return}
        verify(a.resource==b.resource&&a.packed==b.packed&&a.stored==b.stored&&a.a==b.a&&a.b==b.b,"Output metadata mismatch: ${a.name}")
        if(sourceEncryption==NgKeys.MODE && a.payload==null) {
            NativeArchive.compare(input, a.offset, result.input, b.offset, a.stored)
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
                val skip = a.stored - left
                NativeArchive.compare(src, skip, result.input, b.offset + skip, left)
            }
        }
    }
    override fun close(){input.close()}
}
