package com.p4z8n1vr.nve

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Accept only known-compatible NG data, independent of unrelated ELF changes.
 * libgtav.so is read as data only. No external code is loaded or invoked. */
internal class NgKeys private constructor(private val material: ByteArray) {
    companion object {
        const val MODE = 0x0fefffffL
        private const val BASE = 0x110ca6
        private const val END = 0x134844
        private const val WINDOW = 32
        private const val CHUNK = 256 * 1024
        private class Block(val offset: Int, val length: Int, val fingerprint: Int, val digest: String)
        private val blocks = listOf(
            Block(BASE, 256, 747332080, "6590a782f6ad62e59d2f41204eb394a2671398509260b7cd9a368d0d9c832010"),
            Block(0x117a04, 86016, 310826884, "c7ba0b535115fbf54b6e7417b2267f5a2ed90d2d1821d93ed1f0c68769e96386"),
            Block(0x12ca04, 32320, -1217481962, "42950ad77cccdb4d6b0fda3dfcaebced16e66e88be7843f097a2c9fce4e9951b")
        )

        private fun checkElf(file: RandomAccessFile) {
            verify(file.length() >= 64, "Truncated libgtav.so")
            val h = ByteArray(64)
            file.readFully(h)
            fun u(i: Int) = h[i].toInt() and 255
            verify(u(0) == 127 && u(1) == 69 && u(2) == 76 && u(3) == 70 &&
                u(4) == 2 && u(5) == 1 && u(6) == 1 && u(16) == 3 && u(17) == 0 &&
                u(18) == 183 && u(19) == 0, "Expected ARM64 ELF shared library: libgtav.so")
        }

        fun load(root: File, log: (String) -> Unit): NgKeys? {
            val library = contained(root, "lib/libgtav.so")
            if (!library.exists()) return null
            verify(library.isFile && library.canRead(), "Cannot read $library")
            val result = ByteArray(END - BASE)
            RandomAccessFile(library, "r").use { file ->
                checkElf(file)
                val size = file.length()
                val digest = MessageDigest.getInstance("SHA-256")
                val found = BooleanArray(blocks.size)
                var remaining = blocks.size
                var attempts = 0
                fun accept(index: Int, pos: Long) {
                    val block = blocks[index]
                    if (found[index] || pos < 0 || pos > size - block.length) return
                    verify(++attempts <= 256, "Too many ambiguous NG data candidates")
                    val start = block.offset - BASE
                    file.seek(pos)
                    file.readFully(result, start, block.length)
                    digest.update(result, start, block.length)
                    val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    if (hash == block.digest) {
                        found[index] = true
                        remaining--
                    }
                }
                for (i in blocks.indices) accept(i, blocks[i].offset.toLong())
                val relocated = remaining != 0
                if (relocated) {
                    log("NG LIB: checking alternate ARM64 layout")
                    // A rolling prefix only filters candidates. Require the entire
                    // block digest before accepting it, including across chunk boundaries.
                    val buffer = ByteArray(CHUNK + WINDOW - 1)
                    var power = 1
                    repeat(WINDOW - 1) { power *= 257 }
                    var pos = 0L
                    while (remaining > 0 && pos <= size - WINDOW) {
                        val n = minOf(buffer.size.toLong(), size - pos).toInt()
                        file.seek(pos)
                        file.readFully(buffer, 0, n)
                        var hash = 0
                        for (j in 0 until WINDOW) hash = hash * 257 + (buffer[j].toInt() and 255)
                        for (j in 0..(n - WINDOW)) {
                            when (hash) {
                                blocks[0].fingerprint -> accept(0, pos + j)
                                blocks[1].fingerprint -> accept(1, pos + j)
                                blocks[2].fingerprint -> accept(2, pos + j)
                            }
                            if (remaining == 0 || j == n - WINDOW) break
                            hash = (hash - (buffer[j].toInt() and 255) * power) * 257 +
                                (buffer[j + WINDOW].toInt() and 255)
                        }
                        pos += CHUNK
                    }
                }
                verify(file.length() == size, "libgtav.so changed during validation")
                verify(remaining == 0, "Incompatible libgtav.so: ${blocks.size - remaining}/${blocks.size} NG blocks verified ($size bytes)")
                log("NG LIB: verified 3/3 NG blocks ($size bytes, ${if (relocated) "relocated" else "standard"} layout)")
            }
            return NgKeys(result)
        }
    }
    fun decrypt(data: ByteArray, name: String, size: Long): ByteArray {
        verify(name.isNotEmpty() && name.all { it.code in 1..255 } && size in 0..0xffffffffL,
            "Invalid Fuzzy archive identity: $name ($size bytes)")
        val identity = ByteArray(name.length) { name[it].code.toByte() }
        NativeArchive.decryptNg(data, material, identity, size)
        return data
    }
}
