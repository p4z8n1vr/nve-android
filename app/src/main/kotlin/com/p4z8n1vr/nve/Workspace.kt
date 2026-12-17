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

    fun mapping(oiv: File): Mapping = withOiv(oiv) { fd, entries ->
        val assembly = entries.single { it.path.equals("assembly.xml", true) }
        Mapping.read(NativeArchive.extractOiv(fd, assembly).inputStream())
    }
    fun inputs(mapping: Mapping) = mapping.archives.keys.associateWith { contained(input,it) }
    fun asset(source: String): File {
        verify(source.startsWith("mod/"),R.string.error_unsupported_source, source)
        return contained(mod,source.removePrefix("mod/")).also { verify(it.isFile && it.canRead(),R.string.error_missing_asset, source) }
    }
    fun extract(oiv: File, mapping: Mapping, log: (PatchText) -> Unit) {
        // Extract the full content/mod tree; only mapped RPF assets are applied.
        // Never follow archive paths outside the extraction directory.
        val wanted = mapping.sources() + mapping.externalDlc.values
        verify(wanted.all { it.startsWith("mod/") },R.string.error_mod_payload)
        val temp=Files.createTempDirectory(root.toPath(),".mod-stage-").toFile()
        try {
            withOiv(oiv) { fd, directory ->
                val entries = linkedMapOf<String, OivEntry>()
                for (entry in directory) {
                    if (entry.path.startsWith("content/mod/", true))
                        verify(entries.putIfAbsent(key(entry.path), entry) == null, R.string.error_zip_duplicate, entry.path)
                }
                val referenced = wanted.associateBy { key("content/$it") }
                verify(referenced.keys.all { it in entries }, R.string.error_oiv_assets, referenced.filterKeys { it !in entries }.values.joinToString())
                for ((path, entry) in entries) {
                    val source = referenced[path] ?: entry.path.substringAfter('/')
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
            File(temp,".nve-generated").writeText("NVE Android\n")
            if(mod.exists()){verify(mod.isDirectory && File(mod,".nve-generated").isFile && mod.canonicalFile==File(root.canonicalFile,"mod"), R.string.error_unmanaged_mod);verify(mod.deleteRecursively(),R.string.error_replace_extraction)}
            verify(temp.renameTo(mod),R.string.error_publish_mod);log(PatchText(R.string.log_extract, wanted.size))
        } finally { if(temp.exists())temp.deleteRecursively() }
    }
}
