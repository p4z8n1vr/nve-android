package com.p4z8n1vr.nve

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.io.RandomAccessFile

internal object NativeArchive {
    private const val COPY = 0
    private const val COMPARE = 1
    private const val INFLATE = 2
    private const val VALIDATE = 3

    private val loaded by lazy { System.loadLibrary("nve") }

    private inline fun <T> withNative(message: Int, block: () -> T): T {
        try {
            loaded
            return block()
        } catch (e: LinkageError) {
            throw PatchFailure(PatchText(R.string.error_native_detail, PatchText(message), e), e)
        }
    }

    private external fun runPipeline(roots: Int, dlcs: Int, register: Boolean,
                                     callback: java.util.function.IntBinaryOperator)

    fun pipeline(roots: Int, dlcs: Int, register: Boolean, callback: java.util.function.IntBinaryOperator) =
        withNative(R.string.error_native_pipeline) {
            runPipeline(roots, dlcs, register, callback)
        }

    private external fun transformNg(data: ByteArray, material: ByteArray, name: ByteArray, size: Long)
    private external fun expandBinary(data: ByteArray, size: Int): ByteArray

    fun decryptNg(data: ByteArray, material: ByteArray, name: ByteArray, size: Long) =
        withNative(R.string.error_native_ng) { transformNg(data, material, name, size) }

    fun expandCompatibility(data: ByteArray, size: Int) = withNative(R.string.error_native_ng) { expandBinary(data, size) }

    private external fun codec(op: Int, bytes: ByteArray, fields: LongArray, arg: Long, extra: Long)

    fun metadata(op: Int, bytes: ByteArray, arg: Long = 0, extra: Long = 0,
                 fields: LongArray = LongArray(3)): LongArray =
        withNative(R.string.error_native_codec) {
            codec(op, bytes, fields, arg, extra)
            fields
        }

    private external fun process(mode: Int, src: Int, from: Long, dst: Int,
                                 to: Long, stored: Long, expanded: Long)

    private fun run(mode: Int, src: RandomAccessFile, from: Long, dst: RandomAccessFile?,
                    to: Long, stored: Long, expanded: Long) =
        withNative(R.string.error_native_library) {
            ParcelFileDescriptor.dup(src.fd).use { input ->
                if (dst == null) process(mode, input.fd, from, -1, to, stored, expanded)
                else ParcelFileDescriptor.dup(dst.fd).use { output ->
                    process(mode, input.fd, from, output.fd, to, stored, expanded)
                }
            }
        }

    fun copy(src: RandomAccessFile, from: Long, dst: RandomAccessFile, to: Long, size: Long) =
        run(COPY, src, from, dst, to, size, size)

    fun compare(src: RandomAccessFile, from: Long, dst: RandomAccessFile, to: Long, size: Long) =
        run(COMPARE, src, from, dst, to, size, size)

    fun inflate(src: RandomAccessFile, from: Long, stored: Long, expanded: Long,
                dst: RandomAccessFile? = null) =
        run(if (dst == null) VALIDATE else INFLATE, src, from, dst, 0L, stored, expanded)

    private external fun compatCall(mode: Int, original: ByteArray, donor: ByteArray): ByteArray

    fun compatibility(mode: Int, original: ByteArray, donor: ByteArray): ByteArray =
        withNative(R.string.error_native_compatibility) {
            compatCall(mode, original, donor)
        }

    private external fun oivCall(op: Int, src: Int, dst: Int, offset: Long, packed: Long,
                                 size: Long, crc: Long, method: Long, tokens: ByteArray?): ByteArray

    private fun callOiv(op: Int, src: Int = -1, dst: Int = -1, e: OivEntry? = null,
                        tokens: ByteArray? = null): ByteArray =
        withNative(R.string.error_native_oiv) {
            oivCall(op, src, dst, e?.offset ?: 0L, e?.packed ?: 0L,
                e?.size ?: 0L, e?.crc ?: 0L, e?.method ?: 0L, tokens)
        }

    private fun fields(bytes: ByteArray): Iterator<String> =
        bytes.decodeToString(throwOnInvalidSequence = true).removeSuffix("\u0000")
            .let { if (it.isEmpty()) emptyList<String>().iterator() else it.splitToSequence('\u0000').iterator() }

    fun operations(tokens: ByteArray) = fields(callOiv(2, tokens = tokens))

    fun directory(fd: Int): List<OivEntry> {
        val it = fields(callOiv(0, src = fd))
        val result = mutableListOf<OivEntry>()
        while (it.hasNext()) {
            val path = safePath(it.next(), leading = false)
            result.add(OivEntry(path, it.next().toLong(), it.next().toLong(),
                it.next().toLong(), it.next().toLong(), it.next().toLong()))
        }
        return result
    }

    fun extractOiv(fd: Int, e: OivEntry, dest: Int = -1): ByteArray =
        try { callOiv(1, fd, dest, e) }
        catch (error: IOException) { throw PatchFailure(PatchText(R.string.error_oiv_detail, e.path, error), error) }
}

internal data class OivEntry(val path: String, val offset: Long, val packed: Long,
                             val size: Long, val crc: Long, val method: Long)
