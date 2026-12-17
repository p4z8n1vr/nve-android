package com.p4z8n1vr.nve

import java.io.*
import java.nio.file.Files
import android.os.ParcelFileDescriptor

internal class Workspace(val root: File) {
    val input = File(root,"input"); val output = File(root,"output"); val mod = File(root,"mod")
    private val localNgKeys by lazy { NgKeys.load(root) }
    fun ngKeys(): NgKeys? = localNgKeys
    fun initialize() { for (f in listOf(root,input,output,contained(root,"lib"))) verify(f.isDirectory || f.mkdirs(),"Cannot create $f") }
    fun installers(): List<File> = root.listFiles()?.filter { it.isFile && it.extension.equals("oiv",true) }?.sortedBy { it.name } ?: emptyList()
    private fun <T> withOiv(oiv: File, block: (Int, List<OivEntry>) -> T): T =
        ParcelFileDescriptor.open(oiv, ParcelFileDescriptor.MODE_READ_ONLY).use { file ->
            val entries = NativeArchive.directory(file.fd)
            verify(entries.count { it.path.equals("assembly.xml", true) } == 1, "Expected one root assembly.xml")
            block(file.fd, entries)
        }

    fun mapping(oiv: File): Mapping = withOiv(oiv) { fd, entries ->
        val assembly = entries.single { it.path.equals("assembly.xml", true) }
        Mapping.read(NativeArchive.extractOiv(fd, assembly).inputStream())
    }
    fun inputs(mapping: Mapping) = mapping.archives.keys.associateWith { contained(input,it) }
    fun asset(source: String): File {
        verify(source.startsWith("mod/"),"Unsupported source: $source")
        return contained(mod,source.removePrefix("mod/")).also { verify(it.isFile && it.canRead(),"Missing mod asset: $source") }
    }
    fun extract(oiv: File, mapping: Mapping, log: (String)->Unit) {
        // Extract the full content/mod tree; only mapped RPF assets are applied.
        // Never follow archive paths outside the extraction directory.
        val wanted = mapping.sources() + mapping.externalDlc.values
        verify(wanted.all { it.startsWith("mod/") },"Expected content/mod payloads")
        val temp=Files.createTempDirectory(root.toPath(),".mod-stage-").toFile()
        try {
            withOiv(oiv) { fd, directory ->
                val entries = linkedMapOf<String, OivEntry>()
                for (entry in directory) {
                    if (entry.path.startsWith("content/mod/", true))
                        verify(entries.putIfAbsent(key(entry.path), entry) == null, "Duplicate ZIP path: ${entry.path}")
                }
                val referenced = wanted.associateBy { key("content/$it") }
                verify(referenced.keys.all { it in entries }, "Missing OIV assets: ${referenced.filterKeys { it !in entries }.values.joinToString()}")
                for ((path, entry) in entries) {
                    val source = referenced[path] ?: entry.path.substringAfter('/')
                    verify(entry.size in 0L..Rpf.LIMIT, "Unsupported ZIP entry size: $source")
                    verify(entry.size <= root.usableSpace, "Not enough storage for OIV")
                    val relative = source.substringAfter('/')
                    verify(!relative.substringBefore('/').equals(".nve-generated", true), "Reserved extraction marker")
                    val dest = contained(temp, relative)
                    val parent = dest.parentFile ?: throw IOException("No extraction parent")
                    verify(parent.isDirectory || parent.mkdirs(), "Cannot create extraction folder")
                    verify(dest.createNewFile(), "Duplicate extraction target: $relative")
                    ParcelFileDescriptor.open(dest, ParcelFileDescriptor.MODE_WRITE_ONLY).use { out ->
                        NativeArchive.extractOiv(fd, entry, out.fd)
                    }
                }
            }
            File(temp,".nve-generated").writeText("NVE Android\n")
            if(mod.exists()){verify(mod.isDirectory && File(mod,".nve-generated").isFile && mod.canonicalFile==File(root.canonicalFile,"mod"),"Existing mod folder is not managed; rename/remove manually");verify(mod.deleteRecursively(),"Cannot replace previous extraction")}
            verify(temp.renameTo(mod),"Cannot publish mod folder");log("Extracted content/mod to mod/ (${wanted.size} mapped assets)")
        } finally { if(temp.exists())temp.deleteRecursively() }
    }
}
