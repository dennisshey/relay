package com.sidephone.aviary.transport.instagram

import org.json.JSONObject

/**
 * What one inbox poll is allowed to do. A 4xx from the listing must not fan out into a thread
 * fetch per conversation, and a prompt from Instagram stops the loop until the user retries.
 */
object InstagramPoll {

    const val INITIAL_BACKOFF_MS = 30_000L
    const val MAX_BACKOFF_MS = 15 * 60_000L

    private val TERMINAL_AUTH_MARKERS = setOf(
        "login_required",
        "challenge_required",
        "checkpoint_required",
        "consent_required",
    )

    sealed class InboxDecision {
        data object Continue : InboxDecision()
        data object Backoff : InboxDecision()
        data class StopAuth(val reason: String) : InboxDecision()
    }

    data class Outcome(
        val inboxGets: Int,
        val threadIds: List<String>,
        val delayMs: Long?,
        val nextFailureCount: Int,
        val terminalAuthReason: String? = null,
    )

    /** Inbox listing calls a poll makes. [InstagramApi] is the production implementation. */
    interface InboxSource {
        fun fetchInbox(folder: Int? = null): InstagramApi.InboxPage
        fun fetchPendingInbox(): JSONObject?
    }

    data class PollFetch(
        val outcome: Outcome,
        val primary: InstagramApi.InboxPage,
        val general: InstagramApi.InboxPage? = null,
        val pending: JSONObject? = null,
    )

    /**
     * One poll. Holds [gate] for the whole sequence so a second call makes no requests.
     * Primary 2xx continues with General and pending. Primary 4xx or 429 stops after that one GET.
     */
    fun pollOnce(
        source: InboxSource,
        gate: PollGate,
        consecutiveFailures: Int,
        randomUnit: Double,
    ): PollFetch? {
        if (!gate.tryEnter()) return null
        try {
            val primary = source.fetchInbox(null)
            val threads = primary.json?.optJSONObject("inbox")?.optJSONArray("threads")
            val ids = if (threads == null) emptyList() else (0 until threads.length()).mapNotNull { i ->
                threads.optJSONObject(i)?.optString("thread_id")?.takeIf { it.isNotBlank() }
            }
            val outcome = afterInbox(primary.httpStatus, primary.body, ids, consecutiveFailures, randomUnit)
            if (primary.httpStatus !in 200..299 || outcome.terminalAuthReason != null) {
                return PollFetch(outcome, primary)
            }
            val general = source.fetchInbox(1)
            val pending = source.fetchPendingInbox()
            return PollFetch(outcome, primary, general, pending)
        } finally {
            gate.leave()
        }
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

    fun classifyInboxResponse(httpStatus: Int, body: String): InboxDecision {
        if (httpStatus == 429) return InboxDecision.Backoff
        if (httpStatus == 401) return InboxDecision.StopAuth("http_401")
        val marker = terminalAuthMarker(body)
        if (marker != null) return InboxDecision.StopAuth(marker)
        if (httpStatus == 403 && body.contains("login_required", ignoreCase = true)) {
            return InboxDecision.StopAuth("login_required")
        }
        if (httpStatus !in 200..299) return InboxDecision.Backoff
        return InboxDecision.Continue
    }

    private fun terminalAuthMarker(body: String): String? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        fun checkObject(obj: JSONObject?): String? {
            if (obj == null) return null
            for (key in arrayOf("message", "status")) {
                val raw = obj.opt(key) as? String ?: continue
                val normalized = raw.trim().lowercase()
                if (normalized in TERMINAL_AUTH_MARKERS) return normalized
            }
            return null
        }
        return checkObject(json) ?: checkObject(json.optJSONObject("content"))
    }

    fun afterInbox(
        httpStatus: Int,
        body: String,
        threadIdsInListing: List<String>,
        consecutiveFailures: Int,
        randomUnit: Double,
    ): Outcome {
        return when (val decision = classifyInboxResponse(httpStatus, body)) {
            is InboxDecision.StopAuth -> Outcome(
                inboxGets = 1,
                threadIds = emptyList(),
                delayMs = null,
                nextFailureCount = consecutiveFailures + 1,
                terminalAuthReason = decision.reason,
            )
            // 4415001 is this same 4xx: the body has no prompt URL. Back off; do not fetch threads.
            InboxDecision.Backoff -> Outcome(
                inboxGets = 1,
                threadIds = emptyList(),
                delayMs = backoffMs(consecutiveFailures, randomUnit),
                nextFailureCount = consecutiveFailures + 1,
            )
            InboxDecision.Continue -> Outcome(
                inboxGets = 3,
                threadIds = threadIdsForCycle(httpStatus, threadIdsInListing),
                delayMs = null,
                nextFailureCount = 0,
            )
        }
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
