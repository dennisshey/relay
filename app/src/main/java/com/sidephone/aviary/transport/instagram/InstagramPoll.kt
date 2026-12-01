package com.sidephone.aviary.transport.instagram

import org.json.JSONObject

/**
 * What one inbox poll is allowed to do. A 4xx from the listing must not fan out into a thread
 * fetch per conversation, and a prompt from Instagram stops the loop until the user retries.
 */
object InstagramPoll {

    const val INITIAL_BACKOFF_MS = 30_000L
    const val MAX_BACKOFF_MS = 15 * 60_000L

    data class Outcome(
        val inboxGets: Int,
        val threadIds: List<String>,
        val delayMs: Long?,
        val nextFailureCount: Int,
    )

    data class PollCounts(val inboxGets: Int, val threadGets: Int)

    /**
     * A successful primary listing is followed by the General folder and the pending inbox: 3 GETs.
     * A 4xx or 429 stops after the primary GET. Thread ids from the body are not extra requests.
     */
    fun requestCounts(inboxStatus: Int, threadIdsInListing: List<String>): PollCounts {
        val inboxGets = if (inboxStatus in 200..299) 3 else 1
        val threadGets = if (inboxStatus in 200..299) 0 else threadIdsForCycle(inboxStatus, threadIdsInListing).size
        return PollCounts(inboxGets = inboxGets, threadGets = threadGets)
    }

    fun threadIdsForCycle(inboxStatus: Int, threadIds: List<String>): List<String> {
        if (inboxStatus == 429 || inboxStatus in 400..499) return emptyList()
        if (inboxStatus !in 200..299) return emptyList()
        return threadIds.distinct()
    }

    /**
     * Key names plus prompt/url/status values. Drops anything that looks like a token and does
     * not include message text.
     */
    fun responseShape(body: String): String {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return "unparsed"
        val keys = json.keys().asSequence().toList().sorted()
        val content = json.optJSONObject("content")
        val contentKeys = content?.keys()?.asSequence()?.toList()?.sorted().orEmpty()
        val notes = mutableListOf<String>()
        fun consider(key: String, raw: Any?) {
            val value = raw?.toString() ?: return
            if (value.isBlank() || value == "null") return
            val interesting = key.equals("status", true) ||
                key.equals("message", true) ||
                key.contains("prompt", true) ||
                key.contains("url", true) ||
                key.equals("error_code", true)
            if (!interesting) return
            if (value.contains("sessionid", true) || value.contains("Bearer", true)) return
            val shown = if (key.equals("message", true)) value.take(120) else value.take(180)
            if (shown.isEmpty()) return
            notes += "$key=$shown"
        }
        for (key in keys) {
            if (json.optJSONObject(key) == null && json.optJSONArray(key) == null) consider(key, json.opt(key))
        }
        content?.let { obj ->
            for (key in contentKeys) consider(key, obj.opt(key))
        }
        return "keys=${keys.joinToString(",")} content.keys=${contentKeys.joinToString(",")} ${notes.joinToString(" ")}".trim()
    }

    fun afterInbox(
        httpStatus: Int,
        body: String,
        threadIdsInListing: List<String>,
        consecutiveFailures: Int,
        randomUnit: Double,
    ): Outcome {
        // 4415001 is this same 4xx: the body has no prompt URL. Back off; do not fetch threads.
        if (httpStatus == 429 || httpStatus in 400..499 || httpStatus !in 200..299) {
            return Outcome(
                inboxGets = 1,
                threadIds = emptyList(),
                delayMs = backoffMs(consecutiveFailures, randomUnit),
                nextFailureCount = consecutiveFailures + 1,
            )
        }
        return Outcome(
            inboxGets = 3,
            threadIds = threadIdsForCycle(httpStatus, threadIdsInListing),
            delayMs = null,
            nextFailureCount = 0,
        )
    }

    /** Exponential backoff. [randomUnit] 1.0 is the full delay; 0.0 is half. Capped at 15 minutes. */
    fun backoffMs(consecutiveFailures: Int, randomUnit: Double): Long {
        var base = INITIAL_BACKOFF_MS.toDouble()
        repeat(consecutiveFailures.coerceIn(0, 30)) {
            base = (base * 2.0).coerceAtMost(MAX_BACKOFF_MS.toDouble())
        }
        val factor = 0.5 + 0.5 * randomUnit.coerceIn(0.0, 1.0)
        return (base * factor).toLong().coerceAtMost(MAX_BACKOFF_MS)
    }

    /** Second entry while a poll is running is a no-op so two loops cannot both hit Instagram. */
    class PollGate {
        private var inFlight = false

        @Synchronized
        fun tryEnter(): Boolean {
            if (inFlight) return false
            inFlight = true
            return true
        }

        @Synchronized
        fun leave() {
            inFlight = false
        }
    }
}
