package com.p4z8n1vr.nve

import android.content.res.Resources
import java.io.IOException

/** Defer formatting until the UI or the diagnostic log chooses its locale. */
internal class PatchText(private val template: Int, vararg args: Any?) {
    private val args = args
    fun render(strings: Resources): String {
        if (args.isEmpty()) return strings.getString(template)
        val values = args.map {
            when (it) {
                is Throwable -> it.describe(strings)
                is PatchText -> it.render(strings)
                else -> it
            }
        }
        return strings.getString(template, *values.toTypedArray())
    }
}

internal class PatchFailure(val detail: PatchText, cause: Throwable? = null) : IOException(cause)

internal fun Throwable.describe(strings: Resources): String = when (this) {
    is PatchFailure -> detail.render(strings)
    else -> message ?: strings.getString(R.string.log_unknown)
}

internal fun verify(ok: Boolean, template: Int, vararg args: Any?) {
    if (!ok) throw PatchFailure(PatchText(template, *args))
}
