package com.p4z8n1vr.nve

import java.io.*
import java.nio.file.Files
import java.util.zip.ZipFile

internal class Workspace(val root: File) {
    val input = File(root,"input"); val output = File(root,"output"); val mod = File(root,"mod")
    private val localNgKeys by lazy { NgKeys.load(root) }
    fun ngKeys(): NgKeys? = localNgKeys
    fun initialize() { for (f in listOf(root,input,output,contained(root,"lib"))) verify(f.isDirectory || f.mkdirs(),"Cannot create $f") }
    fun installers(): List<File> = root.listFiles()?.filter { it.isFile && it.extension.equals("oiv",true) }?.sortedBy { it.name } ?: emptyList()
    fun mapping(oiv: File): Mapping = ZipFile(oiv).use { zip ->
        val assembly = zip.entries().asSequence().filter { !it.isDirectory && it.name.equals("assembly.xml",true) }.toList()
        verify(assembly.size==1,"Expected one root assembly.xml")
        zip.getInputStream(assembly.single()).use { Mapping.read(it) }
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
            ZipFile(oiv).use { zip ->
                val entries=linkedMapOf<String,java.util.zip.ZipEntry>()
                for(e in zip.entries().asSequence()) {
                    val path=safePath(e.name,leading=false)
                    if(!e.isDirectory && path.startsWith("content/mod/",true)) verify(entries.putIfAbsent(key(path),e)==null,"Duplicate ZIP path: $path")
                }
                val referenced = wanted.associateBy { key("content/$it") }
                verify(referenced.keys.all { it in entries }, "Missing OIV assets: ${referenced.filterKeys { it !in entries }.values.joinToString()}")
                for((path,e) in entries) {
                    val source=referenced[path] ?: safePath(e.name,leading=false).substringAfter('/')
                    verify(e.size in 0..Rpf.LIMIT,"Unsupported ZIP entry size: $source")
                    verify(e.size<=root.usableSpace,"Not enough storage for OIV")
                    val relative=source.substringAfter('/'); verify(!relative.equals(".nve-generated",true),"Reserved extraction marker"); val dest=contained(temp,relative);verify(dest.parentFile!!.isDirectory||dest.parentFile!!.mkdirs(),"Cannot create extraction folder")
                    zip.getInputStream(e).use { stream -> dest.outputStream().buffered().use { out ->
                        var count=0L;val b=ByteArray(256*1024);val crc=java.util.zip.CRC32()
                        while(true){val n=stream.read(b);if(n<0)break;count+=n;verify(count<=e.size,"ZIP size overflow");crc.update(b,0,n);out.write(b,0,n)}
                        verify(count==e.size && crc.value==e.crc,"ZIP size/CRC mismatch: $source")
                    } }
                }
            }
            File(temp,".nve-generated").writeText("NVE Android\n")
            if(mod.exists()){verify(mod.isDirectory && File(mod,".nve-generated").isFile && mod.canonicalFile==File(root.canonicalFile,"mod"),"Existing mod folder is not managed; rename/remove manually");verify(mod.deleteRecursively(),"Cannot replace previous extraction")}
            verify(temp.renameTo(mod),"Cannot publish mod folder");log("Extracted content/mod to mod/ (${wanted.size} mapped assets)")
        } finally { if(temp.exists())temp.deleteRecursively() }
    }
}
