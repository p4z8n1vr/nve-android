package com.p4z8n1vr.nve

import java.io.*
import java.util.function.IntBinaryOperator

internal object Patcher {
    // Stable JNI callback IDs defined in pipeline.hpp.
    private object Step {
        const val EXTRACT = 1
        const val CHECK_INPUT = 2
        const val CHECK_DLC = 3
        const val BEGIN = 4
        const val OPEN_ROOT = 5
        const val ADD_COUNT = 6
        const val ADD = 7
        const val CHILD_COUNT = 8
        const val OPEN_CHILD = 9
        const val REGISTER = 10
        const val WRITE = 11
        const val VERIFY = 12
        const val CLOSE = 13
        const val ATTACH = 14
        const val EXPORT = 15
        const val FINISH = 16
    }

    fun patch(mapping: Mapping, workspace: Workspace, registerDlc: Boolean,
              resources: Boolean, report: android.content.res.Resources, log: (PatchText) -> Unit): File =
        Session(mapping, workspace, registerDlc && mapping.hasRegistrations, resources, report, log).use { it.execute() }

    private class Frame(val plan: Plan, val logical: String, val dest: File,
                        val work: File, val archive: Rpf) : Closeable {
        val adds = plan.adds.values.toList()
        val children = plan.nested.entries.toList()
        val expected = linkedMapOf<String, File>()
        private val temps = mutableListOf<File>()
        fun temp(prefix: String, reserve: Boolean = false): File =
            File.createTempFile(prefix, ".tmp", work).also {
                temps.add(it)
                if (reserve) verify(it.delete(), R.string.error_reserve, prefix)
            }

        override fun close() {
            try { archive.close() } finally { temps.forEach { it.delete() } }
        }
    }

    private class Session(
        val mapping: Mapping, val workspace: Workspace,
        val registerDlc: Boolean, val resources: Boolean, val report: android.content.res.Resources, val log: (PatchText) -> Unit
    ) : IntBinaryOperator, Closeable {
        private val output = workspace.output
        private val work = File(output, ".work")
        private val marker = File(output, "INCOMPLETE.txt")
        private val roots = mapping.archives.entries.toList()
        private var packed = emptyMap<String, Workspace.PackedDlc>()
        private val inputs = workspace.inputs(mapping)
        private val external = mapping.externalDlc.map { (target, source) ->
            "dlcpacks/${target.split('/')[3]}/dlc.rpf" to source
        }
        private val frames = mutableListOf<Frame>()
        private val current get() = frames.last()
        private var pending: File? = null
        private var writer: PrintWriter? = null
        private var ownsWork = false
        private var finished = false
        // A session owns one immutable snapshot. A new run always rechecks the file.
        private val library by lazy { NgKeys.load(workspace.root, ::progress) }
        private fun ngKeys(): NgKeys? = library

        private fun progress(message: PatchText) {
            writer?.let { it.println(message.render(report)); it.flush() }
            log(message)
        }

        fun execute(): File {
            try {
                NativeArchive.pipeline(roots.size, external.size, registerDlc, this)
                verify(finished, R.string.error_session)
                return output
            } catch (e: Exception) {
                val path = frames.lastOrNull()?.logical
                progress(if (path == null) PatchText(R.string.log_failed, e) else PatchText(R.string.log_failed_path, path, e))
                throw e
            }
        }

        private fun prepare() {
            verify(output.listFiles()?.isEmpty() == true, R.string.error_empty_output)
            verify(inputs.values.all { it.isFile && it.canRead() } &&
                inputs.values.map { it.canonicalFile }.distinct().size == inputs.size, R.string.error_input_archives)
            val destinations = inputs.keys.toList() + external.map { it.first }
            verify(destinations.map(::key).distinct().size == destinations.size, R.string.error_output_path)
            packed = workspace.extract(mapping, ::progress)
            for (source in mapping.sources()) {
                val file = workspace.asset(source)
                if (!resources && file.length() >= 4) RandomAccessFile(file, "r").use {
                    verify(Rpf.u(Rpf.read(it, 0, 4), 0, 4) != 0x37435352L,
                        R.string.error_enable_raw, source)
                }
            }
        }

        private fun begin() {
            verify(output.listFiles()?.isEmpty() == true && marker.createNewFile(), R.string.error_output_changed)
            marker.writeText(report.getString(R.string.log_incomplete) + "\n")
            verify(work.mkdir(), R.string.error_work_folder)
            ownsWork = true
            writer = File(output, "patch.log").printWriter()
            mapping.edition?.let { progress(PatchText(R.string.log_edition, PatchText(it))) }
            progress(PatchText(R.string.log_pipeline, roots.size, external.size))
        }

        private fun destination(path: String): File {
            val dest = contained(output, path)
            val parent = dest.parentFile ?: throw PatchFailure(PatchText(R.string.error_output_parent, path))
            verify(parent.isDirectory || parent.mkdirs(), R.string.error_output_folder, path)
            return dest
        }

        private fun open(plan: Plan, logical: String, dest: File, src: File, identity: String = src.name) {
            val archive = Rpf(src, ::ngKeys, identity)
            try { frames.add(Frame(plan, logical, dest, work, archive)) }
            catch (e: Throwable) { archive.close(); throw e }
            if (archive.sourceEncryption == NgKeys.MODE) progress(PatchText(R.string.log_toc, logical))
        }

        private fun add(a: Add) {
            val f = current
            var source = workspace.asset(a.source)
            val target = key(a.target)
            val lights = target == "common/data/ai/weaponcomponents.meta"
            if (frames.size == 1 && key(f.logical) == "update/update.rpf" &&
                (lights || target == "common/data/levels/gta5/weather.xml")) {
                val entry = f.archive.find(a.target) ?: throw PatchFailure(PatchText(R.string.error_missing_original, target))
                val original = f.temp("compat-original", true)
                val merged = f.temp("compat-merged", true)
                try {
                    f.archive.extractCompatibilityBinary(entry, original, ::progress)
                    XmlCompatibility.mergeCompatibility(original, source, merged, lights, ::progress)
                } catch (e: Exception) {
                    throw PatchFailure(PatchText(R.string.error_compat_conversion, target, e), e)
                }
                source = merged
                f.expected[a.target] = merged
            }
            if (a.target.endsWith(".rpf", true))
                progress(PatchText(R.string.log_embedded, a.target))
            f.archive.add(a.target, source, resources, ::progress)
        }

        private fun openChild(index: Int) {
            val parent = current
            val (path, plan) = parent.children[index]
            val logical = "${parent.logical}/$path"
            progress(PatchText(R.string.log_nested, logical))
            val entry = parent.archive.find(path) ?: throw PatchFailure(PatchText(R.string.error_nested_archive, logical))
            val src = parent.temp("nested-original")
            parent.archive.extract(entry, src)
            // The parent owns the patched child until its own writer finishes.
            open(plan, logical, parent.temp("nested-patched", true), src, entry.name)
        }

        private fun register() {
            val f = current
            if (f.plan.registrations.isEmpty()) return
            val target = "common/data/dlclist.xml"
            val entry = f.archive.find(target) ?: throw PatchFailure(PatchText(R.string.error_missing_original, target))
            val limit = 2L * 1024 * 1024
            verify(!entry.dir && !entry.resource && entry.a in 1L until limit, R.string.error_dlclist_binary)
            val src = f.temp("dlclist", true)
            val dst = f.temp("dlclist-new")
            if (entry.payload == null) f.archive.extractCompatibilityBinary(entry, src, ::progress)
            else f.archive.extract(entry, src)
            verify(src.length() in 1L until limit, R.string.error_dlclist_size)
            XmlCompatibility.validateCompatibilityXml(src)
            dst.writeText(XmlCompatibility.register(src.readText(), f.plan.registrations))
            verify(dst.length() in 1L until limit, R.string.error_dlclist_limit)
            XmlCompatibility.validateCompatibilityXml(dst)
            f.archive.add(target, dst, false, ::progress)
            f.expected[target] = dst
        }

        private fun verifyOutput() {
            val f = current
            if (f.expected.isEmpty()) return
            Rpf(f.dest, ::ngKeys).use { reopened ->
                for ((target, merged) in f.expected) {
                    val entry = reopened.find(target) ?: throw PatchFailure(PatchText(R.string.error_missing_output, target))
                    verify(entry.a in 1L..4L*1024*1024, R.string.error_compat_size, target)
                    val actual = f.temp("compat-verified")
                    reopened.extract(entry, actual)
                    verify(merged.readBytes().contentEquals(actual.readBytes()), R.string.error_compat_mismatch, target)
                    progress(PatchText(R.string.log_compat, target))
                }
            }
        }

        private fun export(index: Int) {
            val (path, source) = external[index]
            progress(PatchText(R.string.log_dlc, index + 1, external.size, path))
            val entry = packed[source]
            val temp = if (entry != null) File.createTempFile("dlc-", ".rpf", work) else null
            try {
                if (entry != null) entry.unpack(checkNotNull(temp))
                Rpf(temp ?: workspace.asset(source), ::ngKeys, "dlc.rpf").use { archive ->
                    if (archive.sourceEncryption == NgKeys.MODE) progress(PatchText(R.string.log_toc, path))
                    val renamed = archive.renamePlatformDirectories(::progress)
                    archive.write(destination(path))
                    progress(PatchText(R.string.log_export, path, renamed))
                }
            } catch (e: Exception) {
                throw PatchFailure(PatchText(R.string.error_oiv_detail, path, e), e)
            } finally {
                temp?.delete()
            }
        }

        private fun finish() {
            verify(frames.isEmpty() && pending == null && ownsWork, R.string.error_unfinished)
            if (external.isNotEmpty()) {
                progress(PatchText(if (registerDlc) R.string.log_registered else R.string.log_unregistered))
            }
            verify(writer?.checkError() == false, R.string.error_log_write)
            verify(work.deleteRecursively(), R.string.error_work_cleanup)
            ownsWork = false
            val success = File(output, "SUCCESS.txt")
            marker.writeText(report.getString(R.string.log_success_marker) + "\n")
            verify(!success.exists() && marker.renameTo(success), R.string.error_success_marker)
            finished = true
        }

        override fun applyAsInt(op: Int, index: Int): Int {
            when (op) {
                Step.EXTRACT -> prepare()
                Step.CHECK_INPUT -> Rpf(inputs.getValue(roots[index].key), ::ngKeys).use { }
                Step.CHECK_DLC -> {
                    val source = external[index].second
                    // Deferred packs are parsed and CRC-checked during export.
                    if (mapping.multipart) verify(source in packed, R.string.error_missing_asset, source)
                    else Rpf(workspace.asset(source), ::ngKeys).use { }
                }
                Step.BEGIN -> begin()
                Step.OPEN_ROOT -> {
                    val (path, plan) = roots[index]
                    progress(PatchText(R.string.log_archive, index + 1, roots.size, path))
                    open(plan, path, destination(path), inputs.getValue(path))
                }
                Step.ADD_COUNT -> return current.adds.size
                Step.ADD -> add(current.adds[index])
                Step.CHILD_COUNT -> return current.children.size
                Step.OPEN_CHILD -> openChild(index)
                Step.REGISTER -> register()
                Step.WRITE -> current.archive.write(current.dest)
                Step.VERIFY -> verifyOutput()
                Step.CLOSE -> {
                    val done = frames.removeAt(frames.lastIndex)
                    done.close()
                    if (frames.isNotEmpty()) pending = done.dest
                }
                Step.ATTACH -> {
                    val file = pending ?: throw PatchFailure(PatchText(R.string.error_verified_child))
                    current.archive.add(current.children[index].key, file, resources, ::progress)
                    pending = null
                }
                Step.EXPORT -> export(index)
                Step.FINISH -> finish()
                else -> throw PatchFailure(PatchText(R.string.error_pipeline_operation, op))
            }
            return 0
        }

        override fun close() {
            for (frame in frames.asReversed()) {
                try { frame.close() } catch (e: IOException) { writer?.println(report.getString(R.string.log_close, e.describe(report))) }
            }
            if (ownsWork && !work.deleteRecursively()) writer?.println(report.getString(R.string.log_cleanup))
            writer?.close()
        }
    }
}
