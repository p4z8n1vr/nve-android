package com.p4z8n1vr.nve

import java.io.*
import java.nio.file.Files
import android.os.ParcelFileDescriptor

internal class Workspace(val root: File) {
    val input = File(root,"input"); val output = File(root,"output"); val mod = File(root,"mod")
    fun initialize() { for (f in listOf(root,input,output,contained(root,"lib"))) verify(f.isDirectory || f.mkdirs(),R.string.error_create_directory, f) }
    fun installers(): List<File> = root.listFiles()?.filter { it.isFile && it.extension.equals("oiv",true) }?.sortedBy { it.name } ?: emptyList()
    private fun <T> withOiv(oiv: File, block: (Int, List<OivEntry>) -> T): T =
        ParcelFileDescriptor.open(oiv, ParcelFileDescriptor.MODE_READ_ONLY).use { file ->
            val entries = NativeArchive.directory(file.fd)
            verify(entries.count { it.path.equals("assembly.xml", true) } == 1, R.string.error_root_assembly)
            block(file.fd, entries)
        }

    fun mapping(files: List<File>): Mapping {
        verify(files.size in 1..3, R.string.oiv_multiple)
        return Mapping.read(files.associateWith { file ->
            withOiv(file) { fd, entries ->
                val assembly = entries.single { it.path.equals("assembly.xml", true) }
                parseXml(NativeArchive.extractOiv(fd, assembly).inputStream())
            }
        })
    }

    // Keep only ZIP metadata for Full DLCs until the native pipeline exports them.
    data class PackedDlc(val file: File, val entry: OivEntry) {
        fun unpack(dest: File) {
            verify(entry.size <= dest.usableSpace, R.string.error_storage)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { src ->
                ParcelFileDescriptor.open(dest, ParcelFileDescriptor.MODE_WRITE_ONLY).use { out ->
                    NativeArchive.extractOiv(src.fd, entry, out.fd)
                }
            }
        }
    }

    fun inputs(mapping: Mapping) = mapping.archives.keys.associateWith { contained(input,it) }
    fun asset(source: String): File {
        verify(source.startsWith("mod/"),R.string.error_unsupported_source, source)
        return contained(mod,source.removePrefix("mod/")).also { verify(it.isFile && it.canRead(),R.string.error_missing_asset, source) }
    }
    fun extract(mapping: Mapping, log: (PatchText) -> Unit): Map<String, PackedDlc> {
        val deferred = linkedMapOf<String, PackedDlc>()
        val direct = mapping.sources()
        val wanted = direct + mapping.externalDlc.values
        verify(wanted.all { it.startsWith("mod/") },R.string.error_mod_payload)
        val temp=Files.createTempDirectory(root.toPath(),".mod-stage-").toFile()
        try {
            for (oiv in mapping.installers) withOiv(oiv) { fd, directory ->
                val entries = linkedMapOf<String, OivEntry>()
                for (entry in directory) {
                    if (entry.path.startsWith("content/mod/", true))
                        verify(entries.putIfAbsent(key(entry.path), entry) == null, R.string.error_zip_duplicate, entry.path)
                }
                val referenced = wanted.filter { mapping.owners.getValue(key(it)) == oiv }.associateBy { key("content/$it") }
                verify(referenced.keys.all { it in entries }, R.string.error_oiv_assets, referenced.filterKeys { it !in entries }.values.joinToString())
                for ((path, entry) in entries) {
                    if (mapping.multipart && path !in referenced) continue
                    val source = referenced[path] ?: entry.path.substringAfter('/')
                    if (mapping.multipart && source !in direct) {
                        verify(entry.size in 16L..Rpf.LIMIT, R.string.error_zip_size, source)
                        deferred[source] = PackedDlc(oiv, entry)
                        continue
                    }
                    verify(entry.size in 0L..Rpf.LIMIT, R.string.error_zip_size, source)
                    verify(entry.size <= root.usableSpace, R.string.error_storage)
                    val relative = source.substringAfter('/')
                    verify(!relative.substringBefore('/').equals(".nve-generated", true), R.string.error_reserved_marker)
                    val dest = contained(temp, relative)
                    val parent = dest.parentFile ?: throw PatchFailure(PatchText(R.string.error_extraction_parent))
                    verify(parent.isDirectory || parent.mkdirs(), R.string.error_extraction_folder)
                    verify(dest.createNewFile(), R.string.error_duplicate_target, relative)
                    ParcelFileDescriptor.open(dest, ParcelFileDescriptor.MODE_WRITE_ONLY).use { out ->
                        NativeArchive.extractOiv(fd, entry, out.fd)
                    }
                }
            }
            if (mapping.multipart) {
                val sizes = deferred.values.map { it.entry.size }
                val minimum = sizes.sum() + (sizes.maxOrNull() ?: 0L) + inputs(mapping).values.sumOf { it.length() }
                verify(minimum <= root.usableSpace, R.string.error_full_storage, minimum, root.usableSpace)
            }
            File(temp,".nve-generated").writeText("NVE Android\n")
            if(mod.exists()){verify(mod.isDirectory && File(mod,".nve-generated").isFile && mod.canonicalFile==File(root.canonicalFile,"mod"), R.string.error_unmanaged_mod);verify(mod.deleteRecursively(),R.string.error_replace_extraction)}
            verify(temp.renameTo(mod),R.string.error_publish_mod)
            if (mapping.multipart) log(PatchText(R.string.log_full, direct.size, deferred.size, mapping.skippedShaders))
            else log(PatchText(R.string.log_extract, wanted.size))
            return deferred
        } finally { if(temp.exists())temp.deleteRecursively() }
    }
}
