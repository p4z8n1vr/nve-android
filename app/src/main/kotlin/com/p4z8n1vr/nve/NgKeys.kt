package com.p4z8n1vr.nve

import java.io.File
import java.security.MessageDigest

/** Fuzzy TFIT2 backend for the verified ARM64 launcher build.
 * Only offsets and the transform's lookup wiring are included; key material
 * is read from the user's local library. Never executes or loads libgtav.so. */
internal class NgKeys private constructor(private val material: ByteArray) {
    companion object {
        const val MODE = 0x0fefffffL
        private const val BASE = 0x110ca6
        private const val END = 0x134844
        private const val LIB_SIZE = 71100208L
        private const val LIB_SHA256 = "d033400197c52d7baeafadea0097baca63786a44cd313a0068d7fda54b9ef5bf"
        fun load(root: File): NgKeys? {
            val library = contained(root, "lib/libgtav.so")
            if (!library.exists()) return null
            verify(library.isFile && library.length() == LIB_SIZE,
                "Unsupported Fuzzy library size: $library")
            val bytes = ByteArray(END - BASE)
            val digest = MessageDigest.getInstance("SHA-256")
            var position = 0L
            library.inputStream().use { stream ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    verify(position + n <= LIB_SIZE, "Fuzzy library exceeds expected size")
                    digest.update(buffer, 0, n)
                    val from = maxOf(position, BASE.toLong())
                    val until = minOf(position + n, END.toLong())
                    if (until > from) buffer.copyInto(bytes, (from - BASE).toInt(), (from - position).toInt(), (until - position).toInt())
                    position += n
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            verify(position == LIB_SIZE && hash == LIB_SHA256,
                "Unsupported Fuzzy library build (libgtav.so SHA-256 mismatch)")
            return NgKeys(bytes)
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
