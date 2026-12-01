package com.fregister.android

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small in-memory log so the app can show and copy what happened. */
object L {
    private const val TAG = "FReg"
    private const val MAX = 500
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    var listener: (() -> Unit)? = null

    fun i(msg: String) = add('I', msg)
    fun w(msg: String, t: Throwable? = null) = add('W', withErr(msg, t))
    fun e(msg: String, t: Throwable? = null) = add('E', withErr(msg, t))

    private fun withErr(msg: String, t: Throwable?) =
        if (t == null) msg else "$msg: ${t.javaClass.simpleName}: ${t.message}"

    private fun add(level: Char, msg: String) {
        when (level) {
            'E' -> Log.e(TAG, msg)
            'W' -> Log.w(TAG, msg)
            else -> Log.i(TAG, msg)
        }
        synchronized(this) {
            lines.addLast("${fmt.format(Date())} $level $msg")
            while (lines.size > MAX) lines.removeFirst()
        }
        listener?.invoke()
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
