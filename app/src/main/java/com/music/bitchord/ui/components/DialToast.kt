package com.music.bitchord.ui.components

import android.content.Context
import android.widget.Toast

/**
 * Dial's own toast, drawn in the app's glass. NiffMusic has no toast host of
 * its own yet, so this keeps the call sites (ported from Dial) working on
 * Android's toast.
 */
object DialToast {
    fun makeText(context: Context, message: CharSequence, duration: Int): Toast =
        Toast.makeText(context, message, duration)

    fun makeText(context: Context, message: Int, duration: Int): Toast =
        Toast.makeText(context, message, duration)
}
