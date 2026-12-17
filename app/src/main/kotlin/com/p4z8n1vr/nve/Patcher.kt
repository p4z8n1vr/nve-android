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

    fun patch(oiv: File, mapping: Mapping, workspace: Workspace, registerDlc: Boolean,
              resources: Boolean, log: (String) -> Unit): File =
        Session(oiv, mapping, workspace, registerDlc, resources, log).use { it.execute() }

    private class Frame(val plan: Plan, val logical: String, val dest: File,
                        val work: File, val archive: Rpf) : Closeable {
        val adds = plan.adds.values.toList()
        val children = plan.nested.entries.toList()
        val expected = linkedMapOf<String, File>()
        private val temps = mutableListOf<File>()
        fun temp(prefix: String, reserve: Boolean = false): File =
            File.createTempFile(prefix, ".tmp", work).also {
                temps.add(it)
                if (reserve) verify(it.delete(), "Cannot reserve $prefix")
            }

        override fun close() {
            try { archive.close() } finally { temps.forEach { it.delete() } }
        }
    }

    private class Session(
        val oiv: File, val mapping: Mapping, val workspace: Workspace,
        val registerDlc: Boolean, val resources: Boolean, val log: (String) -> Unit
    ) : IntBinaryOperator, Closeable {
        private val output = workspace.output
        private val work = File(output, ".work")
        private val marker = File(output, "INCOMPLETE.txt")
        private val roots = mapping.archives.entries.toList()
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

        private fun progress(message: String) {
            writer?.let { it.println(message); it.flush() }
            log(message)
        }

        fun execute(): File {
            try {
                NativeArchive.pipeline(roots.size, external.size, registerDlc, this)
                verify(finished, "Incomplete native patch session")
                return output
            } catch (e: Exception) {
                val path = frames.lastOrNull()?.logical
                progress("FAILED: ${path?.let { "$it: " }.orEmpty()}${e.message}")
                throw e
            }
        }

        private fun prepare() {
            verify(output.listFiles()?.isEmpty() == true, "Output must be empty. Move previous results first.")
            verify(inputs.values.all { it.isFile && it.canRead() } &&
                inputs.values.map { it.canonicalFile }.distinct().size == inputs.size, "Missing or duplicate input archives")
            val destinations = inputs.keys.toList() + external.map { it.first }
            verify(destinations.map(::key).distinct().size == destinations.size, "Duplicate output archive path")
            workspace.extract(oiv, mapping, ::progress)
            for (source in mapping.sources()) {
                val file = workspace.asset(source)
                if (!resources && file.length() >= 4) RandomAccessFile(file, "r").use {
                    verify(Rpf.u(Rpf.read(it, 0, 4), 0, 4) != 0x37435352L,
                        "Enable raw RSC7 import to apply this OIV: $source")
                }
            }
        }

        private fun begin() {
            verify(output.listFiles()?.isEmpty() == true && marker.createNewFile(), "Output changed during preflight")
            marker.writeText("Do not use until SUCCESS.txt exists.\n")
            verify(work.mkdir(), "Cannot create work folder")
            ownsWork = true
            writer = File(output, "patch.log").printWriter()
            progress("Native patch pipeline: ${roots.size} archives, ${external.size} external DLCs")
        }

        private fun destination(path: String): File {
            val dest = contained(output, path)
            val parent = dest.parentFile ?: throw IOException("Missing output parent: $path")
            verify(parent.isDirectory || parent.mkdirs(), "Cannot create output folder: $path")
            return dest
        }

        private fun open(plan: Plan, logical: String, dest: File, src: File, identity: String = src.name) {
            val archive = Rpf(src, ::ngKeys, identity)
            try { frames.add(Frame(plan, logical, dest, work, archive)) }
            catch (e: Throwable) { archive.close(); throw e }
            if (archive.sourceEncryption == NgKeys.MODE) progress("NG TOC DECRYPTED $logical; writing OPEN")
        }

        private fun add(a: Add) {
            val f = current
            var source = workspace.asset(a.source)
            val target = key(a.target)
            val lights = target == "common/data/ai/weaponcomponents.meta"
            if (frames.size == 1 && key(f.logical) == "update/update.rpf" &&
                (lights || target == "common/data/levels/gta5/weather.xml")) {
                val entry = f.archive.find(a.target) ?: throw IOException("Missing original $target")
                val original = f.temp("compat-original", true)
                val merged = f.temp("compat-merged", true)
                try {
                    f.archive.extractCompatibilityBinary(entry, original, ::progress)
                    XmlCompatibility.mergeCompatibility(original, source, merged, lights, ::progress)
                } catch (e: Exception) {
                    throw IOException("Compatibility conversion failed: $target: ${e.message}", e)
                }
                source = merged
                f.expected[a.target] = merged
            }
            if (a.target.endsWith(".rpf", true))
                progress("WARN embedded RPF imported without internal platform conversion: ${a.target}")
            f.archive.add(a.target, source, resources, ::progress)
        }

        private fun openChild(index: Int) {
            val parent = current
            val (path, plan) = parent.children[index]
            val logical = "${parent.logical}/$path"
            progress("NESTED $logical")
            val entry = parent.archive.find(path) ?: throw IOException("Missing nested RPF: $logical")
            val src = parent.temp("nested-original")
            parent.archive.extract(entry, src)
            // The parent owns the patched child until its own writer finishes.
            open(plan, logical, parent.temp("nested-patched", true), src, entry.name)
        }

        private fun register() {
            val f = current
            if (f.plan.registrations.isEmpty()) return
            val target = "common/data/dlclist.xml"
            val entry = f.archive.find(target) ?: throw IOException("Missing original $target")
            val limit = 2L * 1024 * 1024
            verify(!entry.dir && !entry.resource && entry.a in 1L until limit, "Invalid dlclist binary or size")
            val src = f.temp("dlclist", true)
            val dst = f.temp("dlclist-new")
            if (entry.payload == null) f.archive.extractCompatibilityBinary(entry, src, ::progress)
            else f.archive.extract(entry, src)
            verify(src.length() in 1L until limit, "Invalid dlclist size")
            XmlCompatibility.validateCompatibilityXml(src)
            dst.writeText(XmlCompatibility.register(src.readText(), f.plan.registrations))
            verify(dst.length() in 1L until limit, "Registered dlclist too large")
            XmlCompatibility.validateCompatibilityXml(dst)
            f.archive.add(target, dst, false, ::progress)
            f.expected[target] = dst
        }

        private fun verifyOutput() {
            val f = current
            if (f.expected.isEmpty()) return
            Rpf(f.dest, ::ngKeys).use { reopened ->
                for ((target, merged) in f.expected) {
                    val entry = reopened.find(target) ?: throw IOException("Missing output $target")
                    verify(entry.a in 1L..4L*1024*1024, "Unexpected compatibility output size: $target")
                    val actual = f.temp("compat-verified")
                    reopened.extract(entry, actual)
                    verify(merged.readBytes().contentEquals(actual.readBytes()), "Compatibility output mismatch: $target")
                    progress("COMPAT VERIFIED: $target")
                }
            }
        }

        private fun export(index: Int) {
            val (path, source) = external[index]
            progress("[DLC ${index+1}/${external.size}] $path")
            Rpf(workspace.asset(source), ::ngKeys).use { archive ->
                if (archive.sourceEncryption == NgKeys.MODE) progress("NG TOC DECRYPTED $path; writing OPEN")
                val renamed = archive.renamePlatformDirectories(::progress)
                archive.write(destination(path))
                progress("EXPORTED $path ($renamed platform directories renamed)")
            }
        }

        private fun finish() {
            verify(frames.isEmpty() && pending == null && ownsWork, "Unfinished archive operations")
            if (external.isNotEmpty()) progress(if (registerDlc)
                "DLCs registered. Copy output/dlcpacks into the game's dlcpacks directory manually."
                else "DLC registrations unchanged; external DLCs exported.")
            verify(writer?.checkError() == false, "Cannot flush patch log")
            verify(work.deleteRecursively(), "Cannot clean work folder")
            ownsWork = false
            val success = File(output, "SUCCESS.txt")
            marker.writeText("RPF structural patch complete. Runtime of this output not verified.\n")
            verify(!success.exists() && marker.renameTo(success), "Cannot publish success marker")
            finished = true
        }

        override fun applyAsInt(op: Int, index: Int): Int {
            when (op) {
                Step.EXTRACT -> prepare()
                Step.CHECK_INPUT -> Rpf(inputs.getValue(roots[index].key), ::ngKeys).use { }
                Step.CHECK_DLC -> Rpf(workspace.asset(external[index].second), ::ngKeys).use { }
                Step.BEGIN -> begin()
                Step.OPEN_ROOT -> {
                    val (path, plan) = roots[index]
                    progress("[${index+1}/${roots.size}] $path")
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
                    val file = pending ?: throw IOException("Missing verified child")
                    current.archive.add(current.children[index].key, file, resources, ::progress)
                    pending = null
                }
                Step.EXPORT -> export(index)
                Step.FINISH -> finish()
                else -> throw IOException("Unknown pipeline operation: $op")
            }
            return 0
        }

        override fun close() {
            for (frame in frames.asReversed()) {
                try { frame.close() } catch (e: IOException) { writer?.println("WARN close: ${e.message}") }
            }
            if (ownsWork && !work.deleteRecursively()) writer?.println("WARN cannot clean .work")
            writer?.close()
        }
    }
}
