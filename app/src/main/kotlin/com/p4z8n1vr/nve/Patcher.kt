package com.p4z8n1vr.nve

import java.io.*
import org.w3c.dom.Element

internal object Patcher {
    fun patch(mapping:Mapping, workspace:Workspace, registerDlc:Boolean, resources:Boolean, log:(String)->Unit):File {
        val inputs=workspace.inputs(mapping);val output=workspace.output
        verify(output.listFiles()?.isEmpty()==true,"Output must be empty. Move previous results first.")
        verify(inputs.values.all{it.isFile && it.canRead()} && inputs.values.map{it.canonicalFile}.distinct().size==inputs.size,"Missing or duplicate input archives")
        mapping.sources().forEach{source ->
            val f=workspace.asset(source)
            if(!resources && f.length()>=4) RandomAccessFile(f,"r").use { r -> verify(Rpf.u(Rpf.read(r,0,4),0,4)!=0x37435352L,"Enable raw RSC7 import to apply this OIV: $source") }
        };inputs.values.forEach{Rpf(it, workspace::ngKeys).use{}}
        // DLC additions are complete archives, not input requirements. Keep the
        // assembly destination pack name (including case) in the export tree.
        val external = mapping.externalDlc.map { (target, source) ->
            val pack = target.split('/')[3]
            "dlcpacks/$pack/dlc.rpf" to workspace.asset(source)
        }
        val destinations = inputs.keys.toList() + external.map { it.first }
        verify(destinations.map(::key).distinct().size == destinations.size, "Duplicate output archive path")
        external.forEach { (_, source) -> Rpf(source, workspace::ngKeys).use {} }
        val marker=File(output,"INCOMPLETE.txt");marker.writeText("Do not use until SUCCESS.txt exists.\n")
        val work=File(output,".work");verify(work.mkdir(),"Cannot create work folder")
        File(output,"patch.log").printWriter().use { writer ->
            val progress:(String)->Unit={s->writer.println(s);writer.flush();log(s)}
            try {
                mapping.archives.entries.forEachIndexed { i,(path,plan) ->
                    val dest=contained(output,path);verify(dest.parentFile!!.isDirectory||dest.parentFile!!.mkdirs(),"Cannot create output path")
                    progress("[${i+1}/${inputs.size}] $path")
                    patchArchive(inputs.getValue(path),dest,plan,workspace,work,path,registerDlc,resources,progress)
                }
                external.forEachIndexed { i, (path, source) ->
                    val dest = contained(output, path)
                    verify(dest.parentFile!!.isDirectory || dest.parentFile!!.mkdirs(), "Cannot create DLC output path: $path")
                    progress("[DLC ${i+1}/${external.size}] $path")
                    Rpf(source, workspace::ngKeys).use { archive ->
                        if (archive.sourceEncryption == NgKeys.MODE) progress("NG TOC DECRYPTED $path; writing OPEN")
                        val renamed = archive.renamePlatformDirectories(progress)
                        archive.write(dest)
                        progress("EXPORTED $path ($renamed platform directories renamed)")
                    }
                }
                progress(if(registerDlc)"DLCs registered. Copy output/dlcpacks into the game's dlcpacks directory manually." else "DLC registrations unchanged; external DLCs exported.")
                verify(work.deleteRecursively(),"Cannot clean work folder");verify(marker.delete(),"Cannot remove incomplete marker")
                File(output,"SUCCESS.txt").writeText("RPF structural patch complete. Fuzzy runtime not verified.\n");return output
            }catch(e:Exception){progress("FAILED: ${e.message}");work.deleteRecursively();throw e}
        }
    }
    fun patchArchive(input:File,output:File,plan:Plan,workspace:Workspace,work:File,logical:String,registerDlc:Boolean,resources:Boolean,log:(String)->Unit,depth:Int=0,archiveName:String=input.name){
        verify(depth<=16,"Nested archive depth limit");val temps=mutableListOf<File>()
        fun temp(prefix:String)=File.createTempFile(prefix,".tmp",work).also{temps.add(it)}
        try{Rpf(input, workspace::ngKeys, archiveName).use{archive->
            if(archive.sourceEncryption==NgKeys.MODE) log("NG TOC DECRYPTED $logical; writing OPEN")
            for(a in plan.adds.values){val source=workspace.asset(a.source);if(a.target.endsWith(".rpf",true))log("WARN embedded RPF imported without internal platform conversion: ${a.target}");archive.add(a.target,source,resources,log)}
            for ((path, n) in plan.nested) {
                val childPath = "$logical/$path"
                log("NESTED $childPath")
                val old = temp("nested-original")
                var mode: Long? = null
                try {
                    val entry = archive.find(path) ?: throw IOException("Missing nested RPF: $childPath")
                    archive.extract(entry, old)
                    mode = inspectNestedArchive(old, childPath, log)
                    val patched = temp("nested-patched")
                    verify(patched.delete(), "Cannot reserve nested output")
                    patchArchive(old, patched, n, workspace, work, childPath,
                        registerDlc, resources, log, depth + 1, entry.name)
                    archive.add(path, patched, resources, log)
                } catch (e: IOException) {
                    if (mode != null && mode != 0L && mode != Rpf.OPEN) {
                        try { retainNestedArchive(old, childPath, workspace, log) }
                        catch (copyError: IOException) { e.addSuppressed(copyError); log("Cannot retain original: ${copyError.message}") }
                    }
                    throw IOException("Nested RPF $childPath: ${e.message}", e)
                }
            }
            if(registerDlc && plan.registrations.isNotEmpty()){val target="common/data/dlclist.xml";val src=temp("dlclist");val dst=temp("dlclist-new");archive.extract(archive.find(target),src);verify(src.length()<2*1024*1024,"dlclist too large");dst.writeText(register(src.readText(),plan.registrations));archive.add(target,dst,false,log)}
            archive.write(output)
        }}finally{temps.forEach{it.delete()}}
    }
    // A complete encrypted child can be imported opaquely, but an archive
    // whose contents must be modified requires a readable directory table.
    // Retain the original child outside the disposable work directory.
    private fun inspectNestedArchive(source: File, logical: String,
                                     log: (String) -> Unit): Long {
        val header = RandomAccessFile(source, "r").use { f ->
            verify(f.length() >= 16, "Truncated RPF7: $logical")
            Rpf.read(f, 0, 16)
        }
        verify(Rpf.u(header, 0, 4) == Rpf.MAGIC, "Not RPF7: $logical")
        val count = Rpf.u(header, 4, 4)
        val names = Rpf.u(header, 8, 4)
        val mode = Rpf.u(header, 12, 4)
        val label = when (mode) {
            0L -> "NONE"
            Rpf.OPEN -> "OPEN"
            0x0ffffff9L -> "AES"
            0x0fefffffL -> "NG"
            else -> "UNKNOWN"
        }
        val hex = "0x" + mode.toString(16).padStart(8, '0')
        log("NESTED HEADER $logical: mode=$label ($hex), size=${source.length()}, entries=$count, names=$names")
        verify(count > 0 && 16L + count * 16L + names <= source.length() &&
            16L + count * 16L + names <= Rpf.MAX_TOC, "Invalid nested TOC bounds: $logical")
        return mode
    }

    private fun retainNestedArchive(source: File, logical: String, workspace: Workspace,
                                    log: (String) -> Unit) {
        val relative = safePath(logical, leading = false)
        // Keep the real basename: NG archive keys depend on name and size.
        val retained = contained(workspace.output, ".diagnostics/$relative")
        verify(retained.parentFile!!.isDirectory || retained.parentFile!!.mkdirs(),
            "Cannot create diagnostics directory")
        verify(!retained.exists(), "Diagnostics file already exists: $retained")
        try {
            source.copyTo(retained, overwrite = false)
            verify(retained.length() == source.length(), "Diagnostics copy size mismatch")
        } catch (e: Exception) {
            retained.delete()
            throw e
        }
        log("BLOCKED ORIGINAL SAVED: ${retained.absolutePath}")
        // The caller propagates the original failure; no entry is skipped.
    }

    fun register(original:String,names:Set<String>):String {
        val root=parseXml(original.byteInputStream());val paths=root.getElementsByTagName("Paths");verify(paths.length==1,"Expected one Paths element")
        val existing=(paths.item(0) as Element).elements().filter{it.tagName=="Item"}.map{key(it.textContent.trim())}.toMutableSet()
        val matches=Regex("(?m)^[ \\t]*</Paths\\s*>").findAll(original).toList();verify(matches.size<=1,"Ambiguous closing tag")
        val at=matches.firstOrNull()?.range?.first?:original.indexOf("</Paths>");verify(at>=0,"Missing Paths close")
        val nl=if("\r\n" in original)"\r\n" else "\n"
        val insertion=names.map{"dlcpacks:/$it/"}.filter{existing.add(key(it))}.joinToString(""){"\t\t<Item>$it</Item>$nl"}
        return (original.substring(0,at)+insertion+original.substring(at)).also{parseXml(it.byteInputStream())}
    }
}
