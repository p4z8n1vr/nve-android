package com.p4z8n1vr.nve

import java.io.*
import java.util.ArrayDeque

/** RPF7 reader; edited NG archives are written OPEN when file payloads are plain. */
internal class Rpf(file: File, private val ngKeys: () -> NgKeys? = { null },
                   private val archiveName: String = file.name) : Closeable {
    companion object {
        const val OPEN = 0x4e45504fL
        const val DIR = 0x7fffff00L
        const val LIMIT = 0x7fffffL * 512
        const val MAX_TOC = 32 * 1024 * 1024
        fun u(b: ByteArray, p: Int, n: Int): Long = (0 until n).fold(0L) { v, i -> v or ((b[p+i].toLong() and 255) shl (8*i)) }
        fun read(f: RandomAccessFile, pos: Long, n: Int) = ByteArray(n).also { f.seek(pos); f.readFully(it) }
        fun resourceSize(flags: Long) = NativeArchive.metadata(3, ByteArray(16), flags)[0]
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
        fun validateArchivePayload(source: File, target: String, log: (PatchText) -> Unit, storedName: String) {
            val encryption = RandomAccessFile(source, "r").use { f ->
                verify(f.length() >= 16, R.string.error_embedded_truncated, source)
                NativeArchive.metadata(0, read(f, 0, 16), f.length())[2]
            }
            when (encryption) {
                OPEN, 0L -> Rpf(source).use { }
                0x0ffffff9L, 0x0fefffffL -> {
                    if (encryption == 0x0fefffffL) {
                        verify(source.name == storedName,
                            R.string.error_opaque_rename, source, target)
                    }
                    val mode = if (encryption == 0x0ffffff9L) "AES" else "NG"
                    log(PatchText(R.string.log_opaque, mode, target))
                }
                else -> throw PatchFailure(PatchText(R.string.error_embedded_encryption, encryption.toString(16), source))
            }
        }

        fun resource(source: File): Pair<Long,Long> = RandomAccessFile(source,"r").use { f ->
            verify(f.length() in 17L..LIMIT,R.string.error_stored_size, f.length(), source)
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
                R.string.error_toc_encryption, archiveName, sourceEncryption.toString(16))
            encryption=if(sourceEncryption==NgKeys.MODE) OPEN else sourceEncryption
            val t=read(input,16,(cnt*16).toInt()); val names=read(input,16+cnt*16,namesLen.toInt())
            if(sourceEncryption==NgKeys.MODE) {
                val material=ngKeys() ?: throw PatchFailure(PatchText(R.string.error_need_library, archiveName))
                material.decrypt(t,archiveName,length)
                material.decrypt(names,archiveName,length)
                verify(u(t,4,4)==DIR,R.string.error_ng_toc, archiveName)
            }
            val rows = NativeArchive.metadata(1, t, namesLen, length, LongArray(cnt.toInt() * 7 + 1))
            val entries=Array(cnt.toInt()) { i ->
                val p = i * 7
                val d = rows[p+1] == 1L
                val no = rows[p]
                verify(no<names.size,R.string.error_name_offset); var end=no.toInt(); while(end<names.size && names[end]!=0.toByte())end++
                verify(end<names.size,R.string.error_name_termination); val name=String(names,no.toInt(),end-no.toInt(),Charsets.UTF_8)
                verify('\uFFFD' !in name && (i==0 || (name.isNotEmpty() && name!="." && name!=".." && '/' !in name && '\\' !in name && name.none(Char::isISOControl))),R.string.error_rpf_name)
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
                                R.string.error_extended_resource, name)
                        }
                    }
                }
            }
            root=entries[0];verify(root.dir,R.string.error_root_directory);val seen=BooleanArray(entries.size);seen[0]=true
            val q=ArrayDeque<Entry>();q.add(root);var visited=1
            while(q.isNotEmpty()){val e=q.remove();for(j in e.first until e.first+e.count){val c=entries[j];verify(!seen[j] && e.children.putIfAbsent(key(c.name),c)==null,R.string.error_cyclic_entry);seen[j]=true;visited++;if(c.dir)q.add(c)}}
            verify(visited==entries.size,R.string.error_unreachable)
            if(sourceEncryption==NgKeys.MODE) {
                // Do not silently relabel encrypted file payloads as plain.
                val encrypted=entries.firstOrNull { !it.dir &&
                    ((!it.resource && it.b!=0L) || (it.resource && it.name.endsWith(".ysc",true))) }
                verify(encrypted==null,R.string.error_ng_payload, archiveName, encrypted?.name)
                // Fuzzy may use non-RSC7 internal resource headers. The TOC
                // flags are authoritative. Validate the stream after 16 bytes
                // before preserving it in an OPEN archive.
                for (e in entries) if (e.resource) {
                    verify(e.stored>=17,R.string.error_ng_truncated, archiveName, e.name)
                    val expected=resourceSize(e.a)+resourceSize(e.b)
                    verify(resourceSize(e.a)>0 && expected<=512L*1024*1024,
                        R.string.error_ng_pages, archiveName, e.name)
                    try { NativeArchive.inflate(input, e.offset + 16, e.stored - 16, expected) }
                    catch(ex:IOException){throw PatchFailure(PatchText(R.string.error_ng_plain, archiveName, e.name, ex),ex)}
                }
            }
        } catch(e:Exception){input.close();throw e}
    }
    /** Rename exact directory components, without touching files or their payloads.
     * Validate every collision before mutating the archive tree. */
    fun renamePlatformDirectories(log: (PatchText) -> Unit): Int {
        data class Rename(val parent: Entry, val entry: Entry, val path: String)
        val queue = ArrayDeque<Pair<Entry, String>>()
        val changes = mutableListOf<Rename>()
        queue.add(root to "")
        while (queue.isNotEmpty()) {
            val (parent, prefix) = queue.removeFirst()
            val x64 = parent.children["x64"]
            if (x64 != null && x64.dir) {
                verify("android" !in parent.children, R.string.error_platform_collision, prefix, prefix)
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
            log(PatchText(R.string.log_rename, path, path.substringBeforeLast('/', "").let { if (it.isEmpty()) "android" else "$it/android" }))
        }
        return changes.size
    }
    fun find(path:String):Entry? { var e=root;for(s in path.split('/')){if(!e.dir)return null;e=e.children[key(s)]?:return null};return e }
    private fun parent(path:String):Entry {var e=root;for(n in safePath(path).split('/').dropLast(1)){e=e.children.getOrPut(key(n)){Entry(n,true)};verify(e.dir,R.string.error_blocked_folder, path)};return e}
    // Decode only bounded original compatibility XML/META payloads.
    // Normal extraction remains strict; unrelated encrypted entries stay opaque.
    fun extractCompatibilityBinary(entry: Entry, decoded: File, log: (PatchText) -> Unit) {
        verify(!entry.dir && !entry.resource && entry.payload == null,
            R.string.error_original_binary, entry.name)
        val limit = 4L * 1024 * 1024
        verify(entry.a in 1L..limit && entry.stored in 1L..limit,
            R.string.error_compat_binary, entry.name)
        verify(!decoded.exists(), R.string.error_compat_exists)
        val bytes = read(input, entry.offset, entry.stored.toInt())
        when (entry.b) {
            0L -> Unit
            NgKeys.MODE -> {
                verify(entry.packed != 0L, R.string.error_ng_uncompressed, entry.name)
                val material = ngKeys() ?: throw PatchFailure(PatchText(R.string.error_binary_library, entry.name))
                material.decrypt(bytes, entry.name, entry.a)
            }
            else -> throw PatchFailure(PatchText(R.string.error_binary_encryption, entry.b.toString(16), entry.name))
        }
        try {
            decoded.outputStream().buffered().use { out ->
                if (entry.packed == 0L) {
                    verify(bytes.size.toLong() == entry.a, R.string.error_binary_size)
                    out.write(bytes)
                } else out.write(NativeArchive.expandCompatibility(bytes, entry.a.toInt()))
            }
            if (entry.b == NgKeys.MODE) log(PatchText(R.string.log_binary, entry.name))
        } catch (ex: Exception) { decoded.delete(); throw ex }
    }
    fun extract(entry:Entry?,output:File){val e=entry?:throw PatchFailure(PatchText(R.string.error_binary_missing));verify(!e.dir&&!e.resource&&e.b==0L,R.string.error_plain_binary, e.name)
        RandomAccessFile(output, "rw").use { out ->
            out.setLength(0)
            val payload = e.payload
            if (payload != null) {
                RandomAccessFile(payload, "r").use { src ->
                    verify(src.length() == e.stored, R.string.error_entry_changed, e.name)
                    NativeArchive.copy(src, 0L, out, 0L, e.stored)
                }
            } else if (e.packed == 0L) {
                NativeArchive.copy(input, e.offset, out, 0L, e.stored)
            } else {
                verify(e.a <= LIMIT, R.string.error_expanded_size)
                NativeArchive.inflate(input, e.offset, e.stored, e.a, out)
            }
        }
    }
    fun add(target:String,source:File,allowResources:Boolean,log: (PatchText) -> Unit){
        val p=parent(target);val name=target.substringAfterLast('/');val old=p.children[key(name)];verify(old==null || !old.dir,R.string.error_replace_directory, target)
        val e=Entry(old?.name?:name,false);e.payload=source;e.stored=source.length();verify(source.isFile && e.stored<=0xffffffffL,R.string.error_invalid_payload, source)
        val magic=if(e.stored>=4)RandomAccessFile(source,"r").use{u(read(it,0,4),0,4)}else 0L
        if(magic==0x37435352L){verify(allowResources,R.string.error_raw_consent, target);verify(old==null||old.resource,R.string.error_overwrite_binary, target);val(a,b)=resource(source);e.resource=true;e.packed=minOf(e.stored,EXTENDED_RESOURCE_SIZE);e.a=a;e.b=b
            if(e.stored>=EXTENDED_RESOURCE_SIZE)log(PatchText(R.string.log_extended, target, e.stored))
            if(old!=null){verify(((old.a ushr 28 shl 4) or (old.b ushr 28))==((a ushr 28 shl 4) or (b ushr 28)),R.string.error_resource_version, target);if(old.a!=a||old.b!=b)log(PatchText(R.string.log_flags, target))}
        }else{verify(old==null||!old.resource,R.string.error_rsc_header, target);if(name.endsWith(".rpf",true))validateArchivePayload(source,target,log,e.name);verify(!Regex(".*\\.(ytd|ydd|ypt|ydr|yft)",RegexOption.IGNORE_CASE).matches(name),R.string.error_expected_rsc, target);e.a=e.stored}
        p.children[key(name)]=e;log(PatchText(if (old == null) R.string.log_add else R.string.log_replace, target))
    }
    fun write(output:File){
        verify(!output.exists(),R.string.error_output_exists, output);val flat=mutableListOf(root);var index=0
        while(index<flat.size){val e=flat[index++];if(e.dir){e.first=if(e.children.isEmpty())0 else flat.size;e.count=e.children.size;flat.addAll(e.children.values.sortedBy{key(it.name)})}}
        verify(16L + flat.size * 16L <= MAX_TOC, R.string.error_toc_limit)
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
                    verify(src.length() == e.stored, R.string.error_payload_changed)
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
        };Rpf(output).use{r->verify(r.length==cursor,R.string.error_output_size);verifyTree(root,r.root,r)} }catch(e:Exception){output.delete();throw e}
    }
    private fun verifyTree(a:Entry,b:Entry,result:Rpf){verify(a.dir==b.dir && a.name==b.name,R.string.error_output_entry);if(a.dir){verify(a.children.keys==b.children.keys,R.string.error_output_directory);a.children.forEach{(k,v)->verifyTree(v,b.children.getValue(k),result)};return}
        verify(a.resource==b.resource&&a.packed==b.packed&&a.stored==b.stored&&a.a==b.a&&a.b==b.b,R.string.error_output_metadata, a.name)
        if(sourceEncryption==NgKeys.MODE && a.payload==null) {
            NativeArchive.compare(input, a.offset, result.input, b.offset, a.stored)
        }
        a.payload?.let { payload ->
            RandomAccessFile(payload,"r").use { src ->
                verify(src.length()==a.stored,R.string.error_payload_size, a.name)
                var left=a.stored
                result.input.seek(b.offset)
                if(a.resource && a.packed==EXTENDED_RESOURCE_SIZE){
                    val expected=storedResourceHeader(read(src,0,16),a.stored)
                    val actual=ByteArray(16);result.input.readFully(actual)
                    verify(expected.contentEquals(actual) && extendedResourceSize(actual)==a.stored,
                        R.string.error_extended_header, a.name)
                    left-=16
                }
                val skip = a.stored - left
                NativeArchive.compare(src, skip, result.input, b.offset + skip, left)
            }
        }
    }
    override fun close(){input.close()}
}
