package com.p4z8n1vr.nve

import java.io.*
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

internal fun verify(ok: Boolean, message: String) { if (!ok) throw IOException(message) }
internal fun key(s: String) = s.lowercase(Locale.ROOT)
internal fun safePath(input: String, map: Boolean = false, leading: Boolean = true): String {
    val raw = input.trim().replace('\\', '/')
    verify(leading || !raw.startsWith('/'), "Absolute path: $input")
    val parts = raw.trimStart('/').split('/').filter { it.isNotEmpty() }
    verify(parts.isNotEmpty() && parts.all { it != "." && it != ".." && ':' !in it && it.none(Char::isISOControl) }, "Unsafe path: $input")
    return parts.joinToString("/") { if (!map) it else when (key(it)) { "x64" -> "android"; "x64e.rpf" -> "androide.rpf"; else -> it } }
}
internal fun contained(root: File, path: String): File {
    val f = File(root, path).canonicalFile
    verify(f.toPath().startsWith(root.canonicalFile.toPath()), "Path escapes folder: $path")
    return f
}
internal fun parseXml(input: InputStream): Element {
    val buffer = ByteArrayOutputStream(); val chunk = ByteArray(8192)
    while (true) { val n = input.read(chunk); if (n < 0) break; verify(buffer.size() + n <= 2 * 1024 * 1024, "XML too large"); buffer.write(chunk, 0, n) }
    val bytes = buffer.toByteArray()
    val text = bytes.toString(Charsets.UTF_8)
    verify(bytes.size <= 2 * 1024 * 1024 && '\u0000' !in text && !text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true), "Unsupported XML")
    val factory = DocumentBuilderFactory.newInstance().apply { isExpandEntityReferences = false }
    val builder = factory.newDocumentBuilder()
    builder.setEntityResolver { _, _ -> throw org.xml.sax.SAXException("External entity blocked") }
    return builder.parse(ByteArrayInputStream(bytes)).documentElement
}
internal fun Element.elements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
internal data class Add(val source: String, val target: String)
internal class Plan {
    val adds = linkedMapOf<String, Add>()
    val nested = linkedMapOf<String, Plan>()
    val registrations = linkedSetOf<String>()
    fun count(): Int = adds.size + registrations.size + nested.values.sumOf { it.count() }
    fun sources(): Sequence<String> = adds.values.asSequence().map { it.source } + nested.values.asSequence().flatMap { it.sources() }
}
internal class Mapping {
    val archives = linkedMapOf<String, Plan>()
    val externalDlc = linkedMapOf<String, String>()
    var ignored = 0; var duplicates = 0; var rawAdds = 0
    private fun walk(element: Element, plan: Plan, depth: Int = 0) {
        verify(depth <= 16 && element.getAttribute("type") == "RPF7", "Unsupported archive/depth")
        for (e in element.elements()) when (e.tagName) {
            "archive" -> walk(e, plan.nested.getOrPut(safePath(e.getAttribute("path"), true)) { Plan() }, depth + 1)
            "add" -> {
                val a = Add(safePath(e.getAttribute("source"), leading = false), safePath(e.textContent, true))
                rawAdds++
                val old = plan.adds.putIfAbsent(key(a.target), a)
                if (old != null) { verify(old == a, "Conflicting mapping: ${a.target}"); duplicates++ }
            }
            "text" -> {
                verify(safePath(e.getAttribute("path"), true).equals("common/data/dlclist.xml", true), "Unsupported text directive")
                for (i in e.elements()) {
                    verify(i.tagName == "insert" && i.getAttribute("where") == "Before" && i.getAttribute("condition") == "Mask" && i.getAttribute("line") == "*</Paths>*", "Unsupported insert")
                    val name = Regex("<Item>dlcpacks:/([A-Za-z0-9_]+)/</Item>").matchEntire(i.textContent.trim())?.groupValues?.get(1) ?: throw IOException("Unsupported DLC registration")
                    plan.registrations.add(name)
                }
            }
            else -> throw IOException("Unsupported archive directive: ${e.tagName}")
        }
    }
    fun sources() = archives.values.asSequence().flatMap { it.sources() }.toSet()
    companion object {
        fun read(input: InputStream): Mapping {
            val m = Mapping(); val root = parseXml(input)
            verify(root.tagName == "package" && root.getAttribute("target") == "Five", "Not GTA V OIV assembly")
            val content = root.elements().singleOrNull { it.tagName == "content" } ?: throw IOException("Missing assembly content")
            for (e in content.elements()) when (e.tagName) {
                "archive" -> { val path = safePath(e.getAttribute("path"), true); verify(path.endsWith(".rpf", true), "Invalid archive path"); m.walk(e, m.archives.getOrPut(path) { Plan() }) }
                "add" -> { val path = safePath(e.textContent, true); if (Regex("update/android/dlcpacks/[^/]+/dlc\\.rpf", RegexOption.IGNORE_CASE).matches(path)) run {
                    val source = safePath(e.getAttribute("source"), leading = false)
                    verify(m.externalDlc.keys.none { it.equals(path, true) }, "Duplicate external DLC: $path")
                    m.externalDlc[path] = source
                } else m.ignored++ }
                "delete" -> m.ignored++
                else -> throw IOException("Unsupported top-level directive: ${e.tagName}")
            }
            m.archives.entries.removeAll { it.value.count() == 0 }
            verify(m.archives.isNotEmpty(), "No RPF operations")
            for (p in m.archives.values) for (name in p.registrations) verify(m.externalDlc.keys.any { it.equals("update/android/dlcpacks/$name/dlc.rpf", true) }, "Registration without external DLC: $name")
            return m
        }
    }
}
