package com.p4z8n1vr.nve

import java.io.*
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

internal fun key(s: String) = s.lowercase(Locale.ROOT)
internal fun safePath(input: String, leading: Boolean = true): String {
    val raw = input.trim().replace('\\', '/')
    verify(leading || !raw.startsWith('/'), R.string.error_absolute_path, input)
    val parts = raw.trimStart('/').split('/').filter { it.isNotEmpty() }
    verify(parts.isNotEmpty() && parts.all { it != "." && it != ".." && ':' !in it && it.none(Char::isISOControl) }, R.string.error_unsafe_path, input)
    return parts.joinToString("/")
}
internal fun contained(root: File, path: String): File {
    val f = File(root, path).canonicalFile
    verify(f.toPath().startsWith(root.canonicalFile.toPath()), R.string.error_outside_folder, path)
    return f
}
internal fun parseXml(input: InputStream): Element {
    val buffer = ByteArrayOutputStream(); val chunk = ByteArray(8192)
    while (true) { val n = input.read(chunk); if (n < 0) break; verify(buffer.size() + n <= 2 * 1024 * 1024, R.string.error_xml_size); buffer.write(chunk, 0, n) }
    val bytes = buffer.toByteArray()
    val text = bytes.toString(Charsets.UTF_8)
    verify(bytes.size <= 2 * 1024 * 1024 && '\u0000' !in text && !text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true), R.string.error_xml_format)
    val factory = DocumentBuilderFactory.newInstance().apply { isExpandEntityReferences = false }
    val builder = factory.newDocumentBuilder()
    builder.setEntityResolver { _, _ -> throw PatchFailure(PatchText(R.string.log_entity)) }
    return builder.parse(ByteArrayInputStream(bytes)).documentElement
}
internal fun Element.elements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
internal data class Add(val source: String, val target: String)
internal data class Plan(
    val adds: MutableMap<String, Add> = linkedMapOf(),
    val nested: MutableMap<String, Plan> = linkedMapOf(),
    val registrations: MutableSet<String> = linkedSetOf()
) {
    fun isEmpty(): Boolean = adds.isEmpty() && registrations.isEmpty() && nested.values.all { it.isEmpty() }
    fun sources(): Sequence<String> = adds.values.asSequence().map { it.source } + nested.values.asSequence().flatMap { it.sources() }
}
internal class Mapping private constructor(val edition: Int?) {
    val multipart get() = edition == R.string.edition_full
    val installers = mutableListOf<File>()
    val owners = linkedMapOf<String, File>()
    var skippedShaders = 0
        private set
    val hasRegistrations: Boolean get() = archives.values.any { it.registrations.isNotEmpty() }

    fun matches(other: Mapping): Boolean =
        edition == other.edition && owners == other.owners && installers == other.installers &&
            skippedShaders == other.skippedShaders && archives == other.archives && externalDlc == other.externalDlc

    val archives = linkedMapOf<String, Plan>()
    val externalDlc = linkedMapOf<String, String>()
    fun sources() = archives.values.asSequence().flatMap { it.sources() }.toSet()

    companion object {
        private fun encode(content: Element): ByteArray {
            val bytes = ByteArrayOutputStream()
            fun field(value: String) {
                val encoded = value.toByteArray()
                verify('\u0000' !in value && bytes.size() + encoded.size + 1 <= 32 * 1024 * 1024, R.string.error_assembly_token)
                bytes.write(encoded)
                bytes.write(0)
            }
            fun emit(e: Element, depth: Int) {
                verify(depth <= 18, R.string.error_assembly_depth)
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
                    verify(e.elements().isEmpty(), R.string.error_assembly_directive)
                    field(e.textContent.trim())
                }
            }
            for (e in content.elements()) emit(e, 0)
            return bytes.toByteArray()
        }

        private fun title(root: Element) = key(root.elements().singleOrNull { it.tagName == "metadata" }
            ?.elements()?.singleOrNull { it.tagName == "name" }?.textContent?.trim().orEmpty())

        fun read(manifests: Map<File, Element>): Mapping {
            val parts = listOf("one", "two", "three").map { "naturalvision evolved - part $it" }
            val ordered = manifests.entries.sortedBy { parts.indexOf(title(it.value)) }
            val names = ordered.map { title(it.value) }
            val full = names.any { it in parts }
            if (full) {
                verify(names == parts, R.string.error_full_parts)
                val ids = ordered.map { key(it.value.getAttribute("id").trim()) }.distinct()
                verify(ids.size == 1 && ids.first().isNotEmpty(), R.string.error_full_identity)
            } else verify(ordered.size == 1, R.string.oiv_multiple)
            val name = names.first()
            val edition = when (name) {
                parts.first() -> R.string.edition_full
                "naturalvision lite", "naturalvision evolved - lite edition" -> R.string.edition_lite
                "naturalvision evolved - classic edition" -> R.string.edition_classic
                else -> null
            }
            val m = Mapping(edition)
            for ((file, root) in ordered) {
                verify(root.tagName == "package" && root.getAttribute("target") == "Five", R.string.error_assembly_game)
                m.installers.add(file)
                append(m, file, root)
            }
            // Parts Two and Three contain only DLCs. Resolve all references once.
            m.archives.entries.removeAll { it.value.isEmpty() }
            verify(m.archives.isNotEmpty(), R.string.error_no_operations)
            for (p in m.archives.values) for (name in p.registrations)
                verify(m.externalDlc.keys.any { it.equals("update/android/dlcpacks/$name/dlc.rpf", true) },
                    R.string.error_unmatched_dlc, name)
            if (full) {
                val registered = m.archives.values.flatMap { it.registrations }.map(::key).toSet()
                val exported = m.externalDlc.keys.map { key(it.split('/')[3]) }.toSet()
                verify(registered == exported && registered.containsAll(listOf("nve", "nve_2", "nve_3")),
                    R.string.error_full_identity)
            }
            return m
        }

        private fun append(m: Mapping, file: File, root: Element) {
            fun claim(source: String) {
                val owner = m.owners.putIfAbsent(key(source), file)
                verify(owner == null || owner == file, R.string.error_mapping_conflict, source)
            }
            val content = root.elements().singleOrNull { it.tagName == "content" }
                ?: throw PatchFailure(PatchText(R.string.error_assembly_content))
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
                    if (m.multipart && key(target).startsWith("common/shaders/")) {
                        m.skippedShaders++
                        continue
                    }
                    claim(a.source)
                    val old = stack.last().adds.putIfAbsent(key(target), a)
                    verify(old == null || old == a, R.string.error_mapping_conflict, target)
                }
                "register" -> stack.last().registrations.add(ops.next())
                "external" -> {
                    val target = path()
                    verify(m.externalDlc.keys.none { it.equals(target, true) }, R.string.error_duplicate_dlc, target)
                    m.externalDlc[target] = path().also { claim(it) }
                }
                "ignore" -> Unit
                else -> throw PatchFailure(PatchText(R.string.error_mapping_operation))
            }
            verify(stack.isEmpty(), R.string.error_mapping_plan)
        }
    }
}
