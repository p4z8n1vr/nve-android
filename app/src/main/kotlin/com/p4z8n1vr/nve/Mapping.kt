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
    fun sources() = archives.values.asSequence().flatMap { it.sources() }.toSet()

    companion object {
        private fun encode(content: Element): ByteArray {
            val bytes = ByteArrayOutputStream()
            fun field(value: String) {
                val encoded = value.toByteArray()
                verify('\u0000' !in value && bytes.size() + encoded.size + 1 <= 32 * 1024 * 1024, "Invalid assembly token")
                bytes.write(encoded)
                bytes.write(0)
            }
            fun emit(e: Element, depth: Int) {
                verify(depth <= 18, "Assembly depth limit")
                val group = e.tagName == "archive" || e.tagName == "text"
                field(e.tagName)
                field(e.getAttribute("path").trim())
                field(e.getAttribute("type"))
                field(e.getAttribute("source").trim())
                field(e.getAttribute("where"))
                field(e.getAttribute("condition"))
                field(e.getAttribute("line"))
                if (group) {
                    field("")
                    for (child in e.elements()) emit(child, depth + 1)
                    field("/")
                } else {
                    verify(e.elements().isEmpty(), "Unexpected nested assembly directive")
                    field(e.textContent.trim())
                }
            }
            for (e in content.elements()) emit(e, 0)
            return bytes.toByteArray()
        }

        fun read(input: InputStream): Mapping {
            val m = Mapping()
            val root = parseXml(input)
            verify(root.tagName == "package" && root.getAttribute("target") == "Five", "Not GTA V OIV assembly")
            val content = root.elements().singleOrNull { it.tagName == "content" }
                ?: throw IOException("Missing assembly content")
            val ops = NativeArchive.operations(encode(content))
            val stack = mutableListOf<Plan>()
            fun path() = safePath(ops.next(), leading = false)
            while (ops.hasNext()) when (ops.next()) {
                "archive" -> {
                    val parent = stack.lastOrNull()?.nested ?: m.archives
                    stack.add(parent.getOrPut(path()) { Plan() })
                }
                "end" -> stack.removeAt(stack.lastIndex)
                "add" -> {
                    val target = path()
                    val a = Add(path(), target)
                    m.rawAdds++
                    val old = stack.last().adds.putIfAbsent(key(target), a)
                    if (old != null) {
                        verify(old == a, "Conflicting mapping: $target")
                        m.duplicates++
                    }
                }
                "register" -> stack.last().registrations.add(ops.next())
                "external" -> {
                    val target = path()
                    verify(m.externalDlc.keys.none { it.equals(target, true) }, "Duplicate external DLC: $target")
                    m.externalDlc[target] = path()
                }
                "ignore" -> m.ignored++
                else -> throw IOException("Unknown native mapping operation")
            }
            verify(stack.isEmpty(), "Incomplete native plan")
            m.archives.entries.removeAll { it.value.count() == 0 }
            verify(m.archives.isNotEmpty(), "No RPF operations")
            for (p in m.archives.values) for (name in p.registrations)
                verify(m.externalDlc.keys.any { it.equals("update/android/dlcpacks/$name/dlc.rpf", true) },
                    "Registration without external DLC: $name")
            return m
        }
    }
}
