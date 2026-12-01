package com.sidephone.aviary.transport.signal

import android.util.Log

/** Metadata only: never log exception messages, response bodies, keys, or recipient addresses. */
internal fun signalInfo(tag: String, message: String) {
    try {
        android.util.Log.i(tag, message)
    } catch (e: RuntimeException) {
        // Host unit tests use a stub android.jar whose Log methods throw.
        if (e.message?.contains("not mocked") != true) throw e
    }
}

/** Metadata only: never log exception messages, response bodies, keys, or recipient addresses. */
internal object SignalDiagnostics {
    fun failure(stage: String, timestamp: Long, error: Throwable) {
        val http = Regex("HTTP (\\d{3})").find(error.message.orEmpty())?.groupValues?.get(1)
        val frames = error.stackTrace.take(8).joinToString(" <- ") {
            "${it.className}.${it.methodName}:${it.lineNumber}"
        }
        Log.w("SignalDelivery", "ts=$timestamp stage=$stage error=${error.javaClass.simpleName} http=${http ?: "none"} at=$frames")
    }
}
