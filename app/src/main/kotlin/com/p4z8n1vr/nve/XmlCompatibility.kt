package com.p4z8n1vr.nve

import java.io.*
import org.w3c.dom.Element

internal object XmlCompatibility {
    fun validateCompatibilityXml(file: File) { parseCompatibilityXml(file) }
    private fun parseCompatibilityXml(file: File): org.w3c.dom.Document {
        verify(file.length() in 1L..4L*1024*1024, R.string.error_compat_xml_size)
        // Decode strictly before parsing; a character stream prevents an XML
        // encoding declaration from reinterpreting the checked bytes.
        val text = Charsets.UTF_8.newDecoder()
            .decode(java.nio.ByteBuffer.wrap(file.readBytes())).toString()
            .removePrefix("\uFEFF")
        // Android's DOM factory need not implement Apache Xerces features.
        // XML requires literal DOCTYPE markup before any entity declarations.
        // Reject both conservatively before invoking the platform parser.
        verify(!text.contains("<!DOCTYPE", ignoreCase = true) &&
            !text.contains("<!ENTITY", ignoreCase = true), R.string.error_xml_declaration)
        val builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        builder.setEntityResolver { _, _ ->
            throw PatchFailure(PatchText(R.string.log_entity))
        }
        val input = org.xml.sax.InputSource(java.io.StringReader(text))
        val document = builder.parse(input)
        verify(document.documentElement != null, R.string.error_xml_root)
        return document
    }
    private class Tokens {
        private val bytes = ByteArrayOutputStream()
        fun add(s: String) {
            val value = s.toByteArray(Charsets.UTF_8)
            verify('\u0000' !in s && bytes.size() + value.size + 1 <= 16 * 1024 * 1024,
                R.string.error_compat_metadata)
            bytes.write(value)
            bytes.write(0)
        }
        fun finish(): ByteArray = bytes.toByteArray()
    }

    private fun sectionData(root: Element, section: String, targets: MutableList<Element>?): ByteArray {
        val group = root.elements().singleOrNull { it.tagName == section }
            ?: throw PatchFailure(PatchText(R.string.error_xml_section, section))
        val tokens = Tokens()
        for (item in group.elements()) {
            verify(item.tagName == "Item", R.string.error_xml_element, section)
            val fields = item.elements()
            val name = fields.singleOrNull { it.tagName == "Name" }
                ?: throw PatchFailure(PatchText(R.string.error_xml_name, section))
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

    fun mergeCompatibility(original: File, donorFile: File, output: File,
                                   lights: Boolean, log: (PatchText) -> Unit) {
        verify(!output.exists(), R.string.error_compat_exists)
        val doc = parseCompatibilityXml(original)
        val donor = parseCompatibilityXml(donorFile)
        val root = if (lights) "CWeaponComponentInfoBlob" else "CContentsOfWeatherXmlFile"
        verify(doc.documentElement.tagName == root && donor.documentElement.tagName == root,
            R.string.error_compat_root, root)
        val sections = if (lights) listOf("Infos") else listOf("WeatherGpuFx", "WeatherTypes")
        var total = 0
        for (section in sections) {
            val targets = mutableListOf<Element>()
            val data = sectionData(doc.documentElement, section, targets)
            val from = sectionData(donor.documentElement, section, null)
            val result = NativeArchive.compatibility(if (lights) 1 else 0, data, from)
                .decodeToString(throwOnInvalidSequence = true).removeSuffix("\u0000").split('\u0000')
            verify(result.size >= 4, R.string.error_compat_counts)
            val nativeCount = result[0].toInt()
            val donorCount = result[1].toInt()
            val extra = result[2].toInt()
            val changes = result[3].toInt()
            verify(changes in 0..targets.size && result.size == 4 + changes * 2, R.string.error_edit_count)
            val seen = BooleanArray(targets.size)
            repeat(changes) { i ->
                val index = result[4 + i * 2].toInt()
                verify(index in targets.indices && !seen[index], R.string.error_edit_index)
                seen[index] = true
                val field = targets[index]
                verify(field.hasAttribute("value") && field.attributes.length == 1 && !field.hasChildNodes(),
                    R.string.error_edit_target)
                field.setAttribute("value", result[5 + i * 2])
            }
            total += changes
            if (lights) {
                log(PatchText(R.string.log_weapon, nativeCount, donorCount, changes, extra, nativeCount - donorCount + extra))
            } else {
                log(PatchText(R.string.log_weather, section, nativeCount, donorCount, changes, extra))
            }
        }
        verify(total > 0, R.string.error_no_changes, root)
        val transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer()
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8")
        output.outputStream().use { stream ->
            transformer.transform(javax.xml.transform.dom.DOMSource(doc), javax.xml.transform.stream.StreamResult(stream))
        }
        validateCompatibilityXml(output)
        if (!lights) log(PatchText(R.string.log_weather_total, total))
    }

    fun register(original: String, names: Set<String>): String {
        fun paths(xml: String): List<String> {
            val groups = parseXml(xml.byteInputStream()).getElementsByTagName("Paths")
            verify(groups.length == 1, R.string.error_paths_element)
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
        verify(paths(result) == expected, R.string.error_dlc_verification)
        return result
    }
}
