package dev.pocketdesk.android.ask

import dev.pocketdesk.android.HostStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Store-and-forward outbox rules for plain typed "Ask FRIDAY" questions
 * (text/links only, never approvals, Yes/No answers, Stop FRIDAY, hard-stop
 * cards or anything with a fingerprint). Kept apart from Android so queue
 * ordering, 10-minute expiry, 5-item cap, dedupe and error classification are
 * unit-tested on the JVM.
 */
object AskOutboxRule {
    /** Most questions waiting at once; the 6th is refused. */
    const val MAX_WAITING = 5

    /** How long a waiting question stays stored before it is dropped: 10 minutes. */
    const val EXPIRY_MS = 10 * 60_000L

    /** One plain typed question waiting to reach the computer. */
    data class Entry(
        val id: String,
        val address: String,
        val port: Int,
        val pairedId: String?,
        val text: String,
        val question: String?,
        val displayText: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
    )

    /** An id recorded as sent before sending, bounded by its item's expiry. */
    data class SentMarker(
        val id: String,
        val expiresAtMs: Long,
    )

    data class State(
        val queue: List<Entry> = emptyList(),
        val sent: List<SentMarker> = emptyList(),
    )

    data class PruneResult(
        val state: State,
        val expired: List<Entry>,
    )

    sealed interface EnqueueResult {
        data class Queued(val state: State, val expired: List<Entry>) : EnqueueResult
        data class Full(val state: State, val expired: List<Entry>) : EnqueueResult
        data class Duplicate(val state: State, val expired: List<Entry>) : EnqueueResult
    }

    data class CancelResult(
        val state: State,
        val expired: List<Entry>,
        val removed: Entry?,
    )

    data class NextResult(
        val state: State,
        val expired: List<Entry>,
        val next: Entry?,
    )

    enum class SendOutcome {
        ANSWERED,
        EXPLICIT_FAILURE,
        UNREACHABLE,
        AMBIGUOUS_FAILURE,
    }

    data class FinishResult(
        val state: State,
        val expired: List<Entry>,
        val removedEntry: Entry?,
    )

    data class OrphanDropResult(
        val state: State,
        val expired: List<Entry>,
        val droppedOrphans: List<Entry>,
    )

    /** Build a plain typed-question entry with a 10-minute expiry from [nowMs]. */
    fun createEntry(
        id: String,
        address: String,
        port: Int,
        pairedId: String?,
        text: String,
        question: String?,
        displayText: String,
        nowMs: Long,
    ): Entry? {
        val cleanId = id.trim()
        val cleanAddress = address.trim()
        val cleanText = text.trim()
        val cleanQuestion = question?.trim()?.takeIf { it.isNotEmpty() }
        val cleanDisplay = displayText.trim()
        if (cleanId.isEmpty() || cleanAddress.isEmpty() || port <= 0 || cleanText.isEmpty() || cleanDisplay.isEmpty()) {
            return null
        }
        return Entry(
            id = cleanId,
            address = cleanAddress,
            port = port,
            pairedId = pairedId?.takeIf { it.isNotBlank() },
            text = cleanText,
            question = cleanQuestion,
            displayText = cleanDisplay,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + EXPIRY_MS,
        )
    }

    private fun isExpired(createdAtMs: Long, expiresAtMs: Long, nowMs: Long): Boolean =
        nowMs >= expiresAtMs || expiresAtMs <= createdAtMs || (expiresAtMs - createdAtMs) > EXPIRY_MS

    /** Drop everything past expiry so nothing is stored beyond 10 minutes. */
    fun prune(state: State, nowMs: Long): PruneResult {
        val expired = mutableListOf<Entry>()
        val keptQueue = mutableListOf<Entry>()
        for (entry in state.queue) {
            if (isExpired(entry.createdAtMs, entry.expiresAtMs, nowMs)) {
                expired += entry
            } else {
                keptQueue += entry
            }
        }
        keptQueue.sortBy { it.createdAtMs }
        val keptSent = state.sent
            .filter { nowMs < it.expiresAtMs }
            .distinctBy { it.id }
        return PruneResult(State(keptQueue, keptSent), expired)
    }

    /** Enqueue [entry] if not a duplicate and under the 5-item cap; oldest stays first. */
    fun enqueue(state: State, entry: Entry, nowMs: Long): EnqueueResult {
        val pruned = prune(state, nowMs)
        if (isExpired(entry.createdAtMs, entry.expiresAtMs, nowMs)) {
            return EnqueueResult.Queued(pruned.state, pruned.expired + entry)
        }
        if (pruned.state.queue.any { it.id == entry.id } || pruned.state.sent.any { it.id == entry.id }) {
            return EnqueueResult.Duplicate(pruned.state, pruned.expired)
        }
        if (pruned.state.queue.size >= MAX_WAITING) {
            return EnqueueResult.Full(pruned.state, pruned.expired)
        }
        val nextQueue = (pruned.state.queue + entry).sortedBy { it.createdAtMs }
        return EnqueueResult.Queued(pruned.state.copy(queue = nextQueue), pruned.expired)
    }

    /** Cancel waiting question [id], returning the removed entry if it was still waiting. */
    fun cancel(state: State, id: String, nowMs: Long): CancelResult {
        val pruned = prune(state, nowMs)
        var removed: Entry? = null
        val kept = pruned.state.queue.filter {
            if (it.id == id) {
                removed = it
                false
            } else {
                true
            }
        }
        return CancelResult(pruned.state.copy(queue = kept), pruned.expired, removed)
    }

    /**
     * Pick the oldest queued question whose id is not currently recorded as sent.
     */
    fun nextToSend(state: State, nowMs: Long): NextResult {
        val pruned = prune(state, nowMs)
        val sentIds = pruned.state.sent.mapTo(HashSet()) { it.id }
        val next = pruned.state.queue.firstOrNull { it.id !in sentIds }
        return NextResult(pruned.state, pruned.expired, next)
    }

    /** Record [id] as sent before sending over the wire, bounded by the item's expiry. */
    fun markSent(state: State, id: String, nowMs: Long): State {
        val pruned = prune(state, nowMs)
        val entry = pruned.state.queue.firstOrNull { it.id == id } ?: return pruned.state
        if (pruned.state.sent.any { it.id == id }) return pruned.state
        return pruned.state.copy(sent = pruned.state.sent + SentMarker(id, entry.expiresAtMs))
    }

    /**
     * Reconcile [state] after a send attempt finishes:
     * - [SendOutcome.ANSWERED] / [SendOutcome.EXPLICIT_FAILURE]: remove queued item and sent marker.
     * - [SendOutcome.UNREACHABLE]: clear sent marker and keep queued item to retry on reconnect.
     * - [SendOutcome.AMBIGUOUS_FAILURE]: remove queued item, keep sent marker until expiry so a retry never asks twice;
     *   except when the computer replays answers by request id ([idAware]): then it is retried like UNREACHABLE.
     */
    fun finishSent(
        state: State,
        id: String,
        outcome: SendOutcome,
        nowMs: Long,
        idAware: Boolean = false,
    ): FinishResult {
        val pruned = prune(state, nowMs)
        val existing = pruned.state.queue.firstOrNull { it.id == id }
        val effective =
            if (outcome == SendOutcome.AMBIGUOUS_FAILURE && idAware) SendOutcome.UNREACHABLE else outcome
        return when (effective) {
            SendOutcome.ANSWERED, SendOutcome.EXPLICIT_FAILURE -> FinishResult(
                state = State(
                    queue = pruned.state.queue.filterNot { it.id == id },
                    sent = pruned.state.sent.filterNot { it.id == id },
                ),
                expired = pruned.expired,
                removedEntry = existing,
            )
            SendOutcome.UNREACHABLE -> FinishResult(
                state = State(
                    queue = pruned.state.queue,
                    sent = pruned.state.sent.filterNot { it.id == id },
                ),
                expired = pruned.expired,
                removedEntry = null,
            )
            SendOutcome.AMBIGUOUS_FAILURE -> FinishResult(
                state = State(
                    queue = pruned.state.queue.filterNot { it.id == id },
                    sent = pruned.state.sent,
                ),
                expired = pruned.expired,
                removedEntry = existing,
            )
        }
    }

    /**
     * Drop queued items whose id is already marked sent on disk from a previous
     * process that died mid-send (i.e. not in [activeInFlightIds]). Their sent
     * markers are kept until expiry so they are never asked twice.
     */
    fun dropOrphanedSent(state: State, activeInFlightIds: Set<String>, nowMs: Long): OrphanDropResult {
        val pruned = prune(state, nowMs)
        val sentIds = pruned.state.sent.mapTo(HashSet()) { it.id }
        val orphans = mutableListOf<Entry>()
        val kept = mutableListOf<Entry>()
        for (entry in pruned.state.queue) {
            if (entry.id in sentIds && entry.id !in activeInFlightIds) {
                orphans += entry
            } else {
                kept += entry
            }
        }
        return OrphanDropResult(pruned.state.copy(queue = kept), pruned.expired, orphans)
    }

    /** Classify a bridge `sendAsk` error into retry/dedupe behavior. */
    fun classifyError(error: String?): SendOutcome {
        if (error == null) return SendOutcome.ANSWERED
        val trimmed = error.trim()
        val lower = trimmed.lowercase()
        return when {
            isUnreachableError(trimmed) -> SendOutcome.UNREACHABLE
            lower == "timed_out" ||
                "timeout" in lower ||
                "timed out" in lower ||
                "connection closed" in lower ||
                "read error" in lower ||
                "failed to send" in lower ||
                "broken pipe" in lower ||
                "connection reset" in lower ||
                "eof" in lower -> SendOutcome.AMBIGUOUS_FAILURE
            else -> SendOutcome.EXPLICIT_FAILURE
        }
    }

    /** Whether [error] means the phone could not reach the computer before sending the ask. */
    fun isUnreachableError(error: String?): Boolean {
        val lower = error?.trim()?.lowercase() ?: return false
        return lower.startsWith("connection failed") ||
            "network is unreachable" in lower ||
            "no route to host" in lower
    }

    /** Whether [entry]'s target computer is still saved and paired with the same identity. */
    fun isHostValid(
        entry: Entry,
        savedHosts: List<HostStore.Host>,
        pairedIdFor: (String) -> String?,
        unpairedBy: (String) -> Boolean,
    ): Boolean {
        val saved = savedHosts.any { it.address == entry.address && it.controlPort == entry.port }
        if (!saved || unpairedBy(entry.address)) return false
        return entry.pairedId == null || pairedIdFor(entry.address) == entry.pairedId
    }

    fun encode(state: State): String {
        val root = JSONObject()
        val queueArr = JSONArray()
        for (e in state.queue) {
            val obj = JSONObject()
                .put("id", e.id)
                .put("address", e.address)
                .put("port", e.port)
                .put("text", e.text)
                .put("display", e.displayText)
                .put("created_at_ms", e.createdAtMs)
                .put("expires_at_ms", e.expiresAtMs)
            if (e.pairedId != null) obj.put("paired_id", e.pairedId)
            if (e.question != null) obj.put("question", e.question)
            queueArr.put(obj)
        }
        val sentArr = JSONArray()
        for (s in state.sent) {
            sentArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("expires_at_ms", s.expiresAtMs),
            )
        }
        root.put("queue", queueArr)
        root.put("sent", sentArr)
        return root.toString()
    }

    fun decode(raw: String?): State {
        if (raw.isNullOrBlank()) return State()
        return runCatching {
            val root = JSONObject(raw)
            val queueArr = root.optJSONArray("queue") ?: JSONArray()
            val queue = (0 until queueArr.length()).mapNotNull { i ->
                val o = queueArr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val address = o.optString("address").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val port = o.optInt("port", 0).takeIf { it > 0 } ?: return@mapNotNull null
                val text = o.optString("text").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val display = o.optString("display").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val created = o.optLong("created_at_ms", -1L).takeIf { it >= 0L } ?: return@mapNotNull null
                val expires = o.optLong("expires_at_ms", -1L).takeIf { it > 0L } ?: return@mapNotNull null
                val pairedId = if (o.has("paired_id") && !o.isNull("paired_id")) {
                    o.optString("paired_id").takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val question = if (o.has("question") && !o.isNull("question")) {
                    o.optString("question").takeIf { it.isNotBlank() }
                } else {
                    null
                }
                Entry(id, address, port, pairedId, text, question, display, created, expires)
            }
            val sentArr = root.optJSONArray("sent") ?: JSONArray()
            val sent = (0 until sentArr.length()).mapNotNull { i ->
                val o = sentArr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val expires = o.optLong("expires_at_ms", -1L).takeIf { it > 0L } ?: return@mapNotNull null
                SentMarker(id, expires)
            }
            State(queue, sent)
        }.getOrDefault(State())
    }
}
