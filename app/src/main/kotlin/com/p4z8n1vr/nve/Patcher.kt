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
                if (mapping.externalDlc.isNotEmpty()) progress(if(registerDlc)"DLCs registered. Copy output/dlcpacks into the game's dlcpacks directory manually." else "DLC registrations unchanged; external DLCs exported.")
                verify(work.deleteRecursively(),"Cannot clean work folder");verify(marker.delete(),"Cannot remove incomplete marker")
                File(output,"SUCCESS.txt").writeText("RPF structural patch complete. Runtime of this output not verified.\n");return output
            }catch(e:Exception){progress("FAILED: ${e.message}");work.deleteRecursively();throw e}
        }
    }
    fun patchArchive(input:File,output:File,plan:Plan,workspace:Workspace,work:File,logical:String,registerDlc:Boolean,resources:Boolean,log:(String)->Unit,depth:Int=0,archiveName:String=input.name){
        verify(depth<=16,"Nested archive depth limit");val temps=mutableListOf<File>()
        fun temp(prefix:String)=File.createTempFile(prefix,".tmp",work).also{temps.add(it)}
        try{Rpf(input, workspace::ngKeys, archiveName).use{archive->
            if(archive.sourceEncryption==NgKeys.MODE) log("NG TOC DECRYPTED $logical; writing OPEN")
            val expected = linkedMapOf<String, File>()
            val compatibility = depth == 0 && key(logical) == "update/update.rpf"
            val weatherTarget = "common/data/levels/gta5/weather.xml"
            val weaponTarget = "common/data/ai/weaponcomponents.meta"
            for (a in plan.adds.values) {
                var source = workspace.asset(a.source)
                val target = key(a.target)
                if (compatibility && (target == weatherTarget || target == weaponTarget)) {
                    val entry = archive.find(a.target) ?: throw IOException("Missing original $target")
                    val original = temp("compat-original")
                    val merged = temp("compat-merged")
                    verify(original.delete() && merged.delete(), "Cannot reserve compatibility work files")
                    try {
                        archive.extractCompatibilityBinary(entry, original, log)
                        mergeCompatibility(original, source, merged, target == weaponTarget, log)
                    } catch (e: Exception) {
                        throw IOException("Compatibility conversion failed: $target: ${e.message}", e)
                    }
                    source = merged
                    expected[a.target] = merged
                }
                if (a.target.endsWith(".rpf",true)) log("WARN embedded RPF imported without internal platform conversion: ${a.target}")
                archive.add(a.target,source,resources,log)
            }
            for ((path, n) in plan.nested) {
                val childPath = "$logical/$path"
                log("NESTED $childPath")
                val old = temp("nested-original")
                try {
                    val entry = archive.find(path) ?: throw IOException("Missing nested RPF: $childPath")
                    archive.extract(entry, old)
                    val patched = temp("nested-patched")
                    verify(patched.delete(), "Cannot reserve nested output")
                    patchArchive(old, patched, n, workspace, work, childPath,
                        registerDlc, resources, log, depth + 1, entry.name)
                    archive.add(path, patched, resources, log)
                } catch (e: IOException) {
                    throw IOException("Nested RPF $childPath: ${e.message}", e)
                }
            }
            if (registerDlc && plan.registrations.isNotEmpty()) {
                val target = "common/data/dlclist.xml"
                val entry = archive.find(target) ?: throw IOException("Missing original $target")
                val limit = 2L * 1024 * 1024
                verify(!entry.dir && !entry.resource && entry.a in 1L until limit,
                    "Invalid dlclist binary or size")
                val src = temp("dlclist")
                val dst = temp("dlclist-new")
                // Original Fuzzy archives can use NG-encrypted binary entries even
                // when their TOC is OPEN. Reuse the bounded XML/META decoder.
                if (entry.payload == null) {
                    verify(src.delete(), "Cannot reserve dlclist work file")
                    archive.extractCompatibilityBinary(entry, src, log)
                } else {
                    // An earlier explicit replacement is already a plain payload.
                    archive.extract(entry, src)
                }
                verify(src.length() in 1L until limit, "Invalid dlclist size")
                validateCompatibilityXml(src)
                dst.writeText(register(src.readText(), plan.registrations))
                verify(dst.length() in 1L until limit, "Registered dlclist too large")
                validateCompatibilityXml(dst)
                archive.add(target, dst, false, log)
                expected[target] = dst
            }
            archive.write(output)
            // Verify the converted payloads before publishing a successful output.
            if (expected.isNotEmpty()) Rpf(output, workspace::ngKeys).use { reopened ->
                for ((target, merged) in expected) {
                    val actual = temp("compat-verified")
                    val entry = reopened.find(target) ?: throw IOException("Missing output $target")
                    verify(entry.a in 1L..4L*1024*1024, "Unexpected compatibility output size: $target")
                    reopened.extract(entry, actual)
                    verify(merged.readBytes().contentEquals(actual.readBytes()), "Compatibility output payload mismatch: $target")
                    log("COMPAT VERIFIED: $target")
                }
            }
        }}finally{temps.forEach{it.delete()}}
    }
    private fun validateCompatibilityXml(file: File) { parseCompatibilityXml(file) }
    private fun parseCompatibilityXml(file: File): org.w3c.dom.Document {
        verify(file.length() in 1L..4L*1024*1024, "Unexpected compatibility XML size")
        // Decode strictly before parsing; a character stream prevents an XML
        // encoding declaration from reinterpreting the checked bytes.
        val text = Charsets.UTF_8.newDecoder()
            .decode(java.nio.ByteBuffer.wrap(file.readBytes())).toString()
            .removePrefix("\uFEFF")
        // Android's DOM factory need not implement Apache Xerces features.
        // XML requires literal DOCTYPE markup before any entity declarations.
        // Reject both conservatively before invoking the platform parser.
        verify(!text.contains("<!DOCTYPE", ignoreCase = true) &&
            !text.contains("<!ENTITY", ignoreCase = true), "DTD/entity declarations are not allowed in compatibility XML")
        val builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        builder.setEntityResolver { _, _ ->
            throw org.xml.sax.SAXException("External XML entities are not allowed")
        }
        val input = org.xml.sax.InputSource(java.io.StringReader(text))
        val document = builder.parse(input)
        verify(document.documentElement != null, "Missing compatibility XML root")
        return document
    }
    private class Tokens {
        private val bytes = ByteArrayOutputStream()
        fun add(s: String) {
            val value = s.toByteArray(Charsets.UTF_8)
            verify('\u0000' !in s && bytes.size() + value.size + 1 <= 16 * 1024 * 1024,
                "Invalid compatibility metadata")
            bytes.write(value)
            bytes.write(0)
        }
        fun finish(): ByteArray = bytes.toByteArray()
    }

    private fun sectionData(root: Element, section: String, targets: MutableList<Element>?): ByteArray {
        val group = root.elements().singleOrNull { it.tagName == section }
            ?: throw IOException("Missing or duplicate section: $section")
        val tokens = Tokens()
        for (item in group.elements()) {
            verify(item.tagName == "Item", "Unexpected element in $section")
            val fields = item.elements()
            val name = fields.singleOrNull { it.tagName == "Name" }
                ?: throw IOException("Expected unique Name in $section")
            tokens.add(name.textContent.trim())
            tokens.add(item.getAttribute("type"))
            for (field in fields) {
                targets?.add(field)
                tokens.add(field.tagName)
                val scalar = field.attributes.length == 1 && field.hasAttribute("value") && !field.hasChildNodes()
                tokens.add(if (scalar) field.getAttribute("value") else "")
            }
            tokens.add("")
        }
        return tokens.finish()
    }

    private fun mergeCompatibility(original: File, donorFile: File, output: File,
                                   lights: Boolean, log: (String) -> Unit) {
        verify(!output.exists(), "Compatibility output already exists")
        val doc = parseCompatibilityXml(original)
        val donor = parseCompatibilityXml(donorFile)
        val root = if (lights) "CWeaponComponentInfoBlob" else "CContentsOfWeatherXmlFile"
        verify(doc.documentElement.tagName == root && donor.documentElement.tagName == root,
            "Unexpected compatibility XML root: $root")
        val sections = if (lights) listOf("Infos") else listOf("WeatherGpuFx", "WeatherTypes")
        var total = 0
        for (section in sections) {
            val targets = mutableListOf<Element>()
            val data = sectionData(doc.documentElement, section, targets)
            val from = sectionData(donor.documentElement, section, null)
            val result = NativeArchive.compatibility(if (lights) 1 else 0, data, from)
                .decodeToString(throwOnInvalidSequence = true).removeSuffix("\u0000").split('\u0000')
            verify(result.size >= 4, "Missing native compatibility counts")
            val nativeCount = result[0].toInt()
            val donorCount = result[1].toInt()
            val extra = result[2].toInt()
            val changes = result[3].toInt()
            verify(changes in 0..targets.size && result.size == 4 + changes * 2, "Invalid native edit count")
            val seen = BooleanArray(targets.size)
            repeat(changes) { i ->
                val index = result[4 + i * 2].toInt()
                verify(index in targets.indices && !seen[index], "Invalid native edit index")
                seen[index] = true
                val field = targets[index]
                verify(field.hasAttribute("value") && field.attributes.length == 1 && !field.hasChildNodes(),
                    "Invalid native edit target")
                field.setAttribute("value", result[5 + i * 2])
            }
            total += changes
            if (lights) {
                log("WEAPON COMPAT: native=$nativeCount, NVE=$donorCount, visual changes=$changes, extra NVE ignored=$extra, native-only retained=${nativeCount - donorCount + extra}")
            } else {
                log("WEATHER COMPAT $section: native=$nativeCount, NVE=$donorCount, numeric changes=$changes, extra NVE entries ignored=$extra")
            }
        }
        verify(total > 0, "No compatible changes found: $root")
        val transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer()
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8")
        output.outputStream().use { stream ->
            transformer.transform(javax.xml.transform.dom.DOMSource(doc), javax.xml.transform.stream.StreamResult(stream))
        }
        validateCompatibilityXml(output)
        if (!lights) log("WEATHER COMPAT: $total numeric changes; native names, references and cycles retained")
    }

    fun register(original: String, names: Set<String>): String {
        fun paths(xml: String): List<String> {
            val groups = parseXml(xml.byteInputStream()).getElementsByTagName("Paths")
            verify(groups.length == 1, "Expected one Paths element")
            return (groups.item(0) as Element).elements().filter { it.tagName == "Item" }
                .map { key(it.textContent.trim().replace('\\', '/')) }
        }
        val existing = paths(original)
        val tokens = Tokens()
        for (path in existing) {
            tokens.add("existing")
            tokens.add(path)
        }
        for (name in names) {
            tokens.add("add")
            tokens.add(name)
        }
        val result = NativeArchive.compatibility(2, original.toByteArray(), tokens.finish())
            .decodeToString(throwOnInvalidSequence = true)
        val expected = existing.toMutableList()
        val seen = existing.toMutableSet()
        for (name in names) {
            val path = key("dlcpacks:/$name/")
            if (seen.add(path)) expected.add(path)
        }
        verify(paths(result) == expected, "DLC path verification failed")
        return result
    }
}
