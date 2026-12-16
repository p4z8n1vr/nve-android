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
                        if (target == weatherTarget) mergeWeatherScalars(original, source, merged, log)
                        else mergeWeaponLights(original, source, merged, log)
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
    internal fun mergeWeaponLights(original: File, donorFile: File, output: File, log: (String) -> Unit) {
        val native = parseCompatibilityXml(original)
        val donor = parseCompatibilityXml(donorFile)
        fun children(e: org.w3c.dom.Element): List<org.w3c.dom.Element> =
            (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? org.w3c.dom.Element }
        fun unique(e: org.w3c.dom.Element, tag: String): org.w3c.dom.Element {
            val found = children(e).filter { it.tagName == tag }
            verify(found.size == 1, "Expected unique weapon element: $tag")
            return found.single()
        }
        fun infos(root: org.w3c.dom.Element): Map<String, org.w3c.dom.Element> {
            val result = linkedMapOf<String, org.w3c.dom.Element>()
            for (item in children(unique(root, "Infos"))) {
                verify(item.tagName == "Item", "Unexpected weapon info element")
                val name = unique(item, "Name").textContent.trim()
                verify(name.isNotEmpty() && !result.containsKey(name), "Invalid or duplicate weapon component: $name")
                result[name] = item
            }
            return result
        }
        verify(native.documentElement.tagName == "CWeaponComponentInfoBlob" &&
            donor.documentElement.tagName == "CWeaponComponentInfoBlob", "Unexpected weapon XML root")
        verify(!output.exists(), "Weapon merge output already exists")
        val target = infos(native.documentElement)
        val source = infos(donor.documentElement)
        val color = Regex("0[xX][0-9a-fA-F]{8}")
        val lightFields = setOf("MainLightIntensity", "MainLightColor", "MainLightRange", "MainLightFalloffExponent",
            "MainLightInnerAngle", "MainLightOuterAngle", "MainLightCoronaIntensity", "MainLightVolumeIntensity",
            "MainLightVolumeSize", "MainLightVolumeExponent", "MainLightVolumeOuterColor", "MainLightShadowFadeDistance",
            "MainLightSpecularFadeDistance", "SecondaryLightIntensity", "SecondaryLightColor", "SecondaryLightRange",
            "SecondaryLightFalloffExponent", "SecondaryLightInnerAngle", "SecondaryLightOuterAngle",
            "SecondaryLightVolumeIntensity", "SecondaryLightVolumeSize", "SecondaryLightVolumeExponent",
            "SecondaryLightVolumeOuterColor", "SecondaryLightFadeDistance")
        var total = 0
        for ((name, item) in target) {
            if (item.getAttribute("type") != "CWeaponComponentFlashLightInfo") continue
            val match = source[name] ?: continue
            verify(match.getAttribute("type") == item.getAttribute("type"), "Weapon component type mismatch: $name")
            val fields = children(item).groupBy { it.tagName }
            val fromFields = children(match).groupBy { it.tagName }
            var changes = 0
            for (tag in lightFields) {
                val field = fields[tag]?.singleOrNull() ?: continue
                val from = fromFields[tag]?.singleOrNull() ?: continue
                if (field.attributes.length != 1 || from.attributes.length != 1 ||
                    !field.hasAttribute("value") || !from.hasAttribute("value") ||
                    field.hasChildNodes() || from.hasChildNodes()) continue
                val before = field.getAttribute("value")
                val after = from.getAttribute("value")
                if (before == after) continue
                if (tag.endsWith("Color")) {
                    if (!color.matches(before) || !color.matches(after)) continue
                } else {
                    val a = before.toDoubleOrNull() ?: continue
                    val b = after.toDoubleOrNull() ?: continue
                    if (!a.isFinite() || !b.isFinite() || a == b) continue
                }
                field.setAttribute("value", after)
                changes++
            }
            total += changes
            log("WEAPON COMPAT $name: visual changes=$changes")
        }
        verify(total > 0, "No compatible weapon light changes found")
        val transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer()
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8")
        output.outputStream().use { stream ->
            transformer.transform(javax.xml.transform.dom.DOMSource(native), javax.xml.transform.stream.StreamResult(stream))
        }
        parseCompatibilityXml(output)
        log("WEAPON COMPAT: native=${target.size}, NVE=${source.size}, visual changes=$total, extra NVE ignored=${source.keys.minus(target.keys).size}, native-only retained=${target.keys.minus(source.keys).size}")
    }
    internal fun mergeWeatherScalars(original: File, mod: File, output: File, log: (String) -> Unit) {
        val native = parseCompatibilityXml(original)
        val donor = parseCompatibilityXml(mod)
        fun children(node: org.w3c.dom.Element): List<org.w3c.dom.Element> =
            (0 until node.childNodes.length).mapNotNull { node.childNodes.item(it) as? org.w3c.dom.Element }
        fun unique(node: org.w3c.dom.Element, tag: String): org.w3c.dom.Element {
            val matches = children(node).filter { it.tagName == tag }
            verify(matches.size == 1, "Expected unique weather element: $tag")
            return matches.single()
        }
        fun items(section: org.w3c.dom.Element): Map<String, org.w3c.dom.Element> {
            val entries = linkedMapOf<String, org.w3c.dom.Element>()
            for (item in children(section)) {
                verify(item.tagName == "Item", "Unexpected weather list element")
                val name = unique(item, "Name").textContent.trim()
                verify(name.isNotEmpty() && !entries.containsKey(name), "Invalid/duplicate weather name: $name")
                entries[name] = item
            }
            return entries
        }
        val root = native.documentElement
        val donorRoot = donor.documentElement
        verify(root.tagName == "CContentsOfWeatherXmlFile" && donorRoot.tagName == root.tagName,
            "Unexpected weather XML root")
        verify(!output.exists(), "Weather merge output already exists")
        var total = 0
        for (section in listOf("WeatherGpuFx", "WeatherTypes")) {
            val source = items(unique(donorRoot, section))
            val target = items(unique(root, section))
            var changes = 0
            for ((name, item) in target) {
                val match = source[name] ?: continue
                val nativeFields = children(item)
                val donorFields = children(match).groupBy { it.tagName }
                for (field in nativeFields) {
                    if (nativeFields.count { it.tagName == field.tagName } != 1) continue
                    val from = donorFields[field.tagName]?.singleOrNull() ?: continue
                    if (field.attributes.length != 1 || from.attributes.length != 1 ||
                        !field.hasAttribute("value") || !from.hasAttribute("value") ||
                        field.hasChildNodes() || from.hasChildNodes()) continue
                    val old = field.getAttribute("value").toDoubleOrNull() ?: continue
                    val value = from.getAttribute("value")
                    val updated = value.toDoubleOrNull() ?: continue
                    if (!old.isFinite() || !updated.isFinite() || old == updated) continue
                    field.setAttribute("value", value)
                    changes++
                }
            }
            total += changes
            log("WEATHER COMPAT $section: native=${target.size}, NVE=${source.size}, numeric changes=$changes, extra NVE entries ignored=${source.keys.minus(target.keys).size}")
        }
        verify(total > 0, "No compatible weather scalar changes found")
        val transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer()
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8")
        output.outputStream().use { stream ->
            transformer.transform(javax.xml.transform.dom.DOMSource(native), javax.xml.transform.stream.StreamResult(stream))
        }
        validateCompatibilityXml(output)
        log("WEATHER COMPAT: $total numeric changes; native names, references and cycles retained")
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
