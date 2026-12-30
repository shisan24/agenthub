package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class OutboxItem(
    val submissionId: String,
    val hostId: String,
    val profile: String,
    val sessionId: String,
    val text: String,
    val createdAt: Long,
    val status: String,
    val attachments: List<OutboxAttachment> = emptyList(),
)

object OutboxStatus {
    const val PENDING = "pending"
    const val SENDING = "sending"
    const val UNKNOWN = "unknown"
    const val FAILED = "failed"
    val ALL: Set<String> = setOf(PENDING, SENDING, UNKNOWN, FAILED)

    fun label(status: String): String = when (status) {
        PENDING -> "待发"
        SENDING -> "发送中"
        UNKNOWN -> "回执不明"
        FAILED -> "发送失败"
        else -> status
    }
}

/**
 * Local outbox for prompt submissions.
 *
 * Semantics (protocol-v2 §3.3 / fixtures/native/04-outbox-and-unknown.json):
 * - Persist the item before sending (status pending -> sending).
 * - Only a prompt.submit receipt removes the item (status delivered == deleted).
 * - Disconnect / timeout / unclear receipt marks the item unknown; unknown is never
 *   auto-resent and never auto-removed. After a process restart an in-flight
 *   "sending" item is downgraded to unknown as well.
 * - A manual resend reuses the original submissionId (never generates a new one).
 * - Discard removes only the local row.
 * - Capacity is capped at [MAX_ITEMS]; when full, new items are rejected and old
 *   items are kept untouched.
 */
class OutboxStore(
    private val store: StringStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var items: MutableList<OutboxItem> = ArrayList()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun all(): List<OutboxItem> = items.toList()

    @Synchronized
    fun count(): Int = items.size

    @Synchronized
    fun find(submissionId: String): OutboxItem? =
        items.firstOrNull { it.submissionId == submissionId }

    /**
     * Persists a new outbox item before sending. Returns false (and leaves every
     * existing item untouched) when the store is full, the item is invalid, or the
     * write to durable storage failed.
     */
    @Synchronized
    fun enqueue(item: OutboxItem): Boolean {
        if (item.submissionId.isBlank() || item.sessionId.isBlank()) return false
        if (item.text.isBlank() && item.attachments.isEmpty()) return false
        if (items.any { it.submissionId == item.submissionId }) return false
        if (items.size >= MAX_ITEMS) return false
        val normalized = item.copy(
            createdAt = if (item.createdAt > 0L) item.createdAt else clockMs(),
            status = if (item.status in OutboxStatus.ALL) item.status else OutboxStatus.PENDING,
        )
        items.add(normalized)
        if (!persist()) {
            items.removeAt(items.lastIndex)
            return false
        }
        return true
    }

    @Synchronized
    fun markSending(submissionId: String): Boolean =
        update(submissionId) { it.copy(status = OutboxStatus.SENDING) }

    /** Receipt received: the item has been delivered and is removed from the local outbox. */
    @Synchronized
    fun markDelivered(submissionId: String): Boolean {
        val index = items.indexOfFirst { it.submissionId == submissionId }
        if (index < 0) return false
        val removed = items.removeAt(index)
        if (!persist()) {
            items.add(index, removed)
            return false
        }
        return true
    }

    @Synchronized
    fun markUnknown(submissionId: String): Boolean =
        update(submissionId) { it.copy(status = OutboxStatus.UNKNOWN) }

    @Synchronized
    fun markFailed(submissionId: String): Boolean =
        update(submissionId) { it.copy(status = OutboxStatus.FAILED) }

    /**
     * Explicit user-confirmed resend: returns the original item (same submissionId,
     * same session/text) marked as sending. Returns null when the item is gone or
     * the status could not be persisted (in-memory state is rolled back).
     */
    @Synchronized
    fun resend(submissionId: String): OutboxItem? {
        val index = items.indexOfFirst { it.submissionId == submissionId }
        if (index < 0) return null
        val previous = items[index]
        val updated = previous.copy(status = OutboxStatus.SENDING)
        items[index] = updated
        if (!persist()) {
            items[index] = previous
            return null
        }
        return updated
    }

    /** Deletes the local row only; never touches the server. Returns null when missing or not persisted. */
    @Synchronized
    fun discard(submissionId: String): OutboxItem? {
        val index = items.indexOfFirst { it.submissionId == submissionId }
        if (index < 0) return null
        val removed = items.removeAt(index)
        if (!persist()) {
            items.add(index, removed)
            return null
        }
        return removed
    }

    private fun update(submissionId: String, f: (OutboxItem) -> OutboxItem): Boolean {
        val index = items.indexOfFirst { it.submissionId == submissionId }
        if (index < 0) return false
        val previous = items[index]
        items[index] = f(previous)
        if (!persist()) {
            items[index] = previous
            return false
        }
        return true
    }

    private fun loadFromDisk() {
        val raw = store.get(KEY) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val out = ArrayList<OutboxItem>(arr.length())
        var changed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val subId = o.optString("submission_id", "").ifBlank { o.optString("submissionId", "") }
            val sid = o.optString("sessionId", "").ifBlank { o.optString("session_id", "") }
            val text = o.optString("text", "")
            val attachments = AttachmentCodec.parseStored(o.optJSONArray("attachments"))
            if (subId.isBlank() || sid.isBlank() || (text.isBlank() && attachments.isEmpty())) continue
            if (out.any { it.submissionId == subId }) continue
            val storedStatus = o.optString("status", OutboxStatus.UNKNOWN)
            // An item that was "sending" when the process died has an unclear receipt.
            val status = when {
                storedStatus == OutboxStatus.SENDING -> {
                    changed = true
                    OutboxStatus.UNKNOWN
                }
                storedStatus in OutboxStatus.ALL -> storedStatus
                else -> {
                    changed = true
                    OutboxStatus.UNKNOWN
                }
            }
            val createdAt = o.optLong("createdAt", 0L).let { if (it > 0L) it else o.optLong("created_at", 0L) }
            out.add(
                OutboxItem(
                    submissionId = subId,
                    hostId = o.optString("hostId", "").ifBlank { o.optString("host_id", "") },
                    profile = o.optString("profile", "default").ifBlank { "default" },
                    sessionId = sid,
                    text = text,
                    createdAt = createdAt,
                    status = status,
                    attachments = attachments,
                )
            )
        }
        items = out
        if (changed) persist()
    }

    /** Returns true when the outbox JSON was durably written. */
    private fun persist(): Boolean {
        val arr = JSONArray()
        for (it in items) {
            val o = JSONObject()
                .put("submission_id", it.submissionId)
                .put("hostId", it.hostId)
                .put("profile", it.profile)
                .put("sessionId", it.sessionId)
                .put("text", it.text)
                .put("createdAt", it.createdAt)
                .put("status", it.status)
            if (it.attachments.isNotEmpty()) o.put("attachments", AttachmentCodec.storedJson(it.attachments))
            arr.put(o)
        }
        return runCatching { store.put(KEY, arr.toString()) }.getOrDefault(false)
    }

    companion object {
        const val MAX_ITEMS = 200
        const val KEY = "hermes.outbox.v2"

        fun newSubmissionId(): String =
            "k" + UUID.randomUUID().toString().replace("-", "").take(12)

        fun newRequestId(): String =
            "r_" + UUID.randomUUID().toString().replace("-", "").take(10)
    }
}
