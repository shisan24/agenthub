package com.tangxy.agenthub.data

import java.util.UUID

/**
 * Pure share-inbound ledger (protocol-v2 §5.3, fixtures/native/03-share-v2.json):
 * each share gets a new shareId; applying writes the draft first, records the ledger, then ACKs
 * (removes the pending item). Re-delivery of an applied shareId only ACKs, never appends twice.
 */
data class PendingShare(
    val shareId: String,
    val text: String,
    val at: Long,
)

data class ShareLedgerEntry(
    val scope: String,
    val sid: String,
    val at: Long,
)

object ShareIds {
    private val RE = Regex("^[A-Za-z0-9_-]{8,96}$")

    fun isValid(id: String): Boolean = RE.matches(id)

    fun newId(): String = "sh_" + UUID.randomUUID().toString().replace("-", "").take(16)
}

class PendingShareStore(private val store: StringStore) {

    fun list(): List<PendingShare> {
        val raw = store.get(KEY) ?: return emptyList()
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PendingShare>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("shareId", "")
            val text = o.optString("text", "")
            if (!ShareIds.isValid(id) || text.isBlank()) continue
            out.add(PendingShare(id, text, o.optLong("at", 0L)))
        }
        return out
    }

    fun enqueue(share: PendingShare): Boolean {
        if (!ShareIds.isValid(share.shareId) || share.text.isEmpty()) return false
        val current = list()
        if (current.any { it.shareId == share.shareId }) return false
        put(current + share)
        return true
    }

    fun find(shareId: String): PendingShare? = list().firstOrNull { it.shareId == shareId }

    /** ACK: removes the pending share. Unknown ids are a no-op. */
    fun ack(shareId: String) {
        val current = list()
        val next = current.filterNot { it.shareId == shareId }
        if (next.size != current.size) put(next)
    }

    private fun put(list: List<PendingShare>) {
        if (list.isEmpty()) {
            store.remove(KEY)
            return
        }
        val arr = org.json.JSONArray()
        for (s in list) {
            arr.put(
                org.json.JSONObject()
                    .put("shareId", s.shareId)
                    .put("text", s.text)
                    .put("at", s.at)
            )
        }
        store.put(KEY, arr.toString())
    }

    companion object {
        const val KEY = "hermes.pendingShare.v2"
    }
}

class ShareLedger(
    private val store: StringStore,
    private val now: () -> Long = System::currentTimeMillis,
) {

    fun entries(): Map<String, ShareLedgerEntry> {
        val raw = store.get(KEY) ?: return emptyMap()
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, ShareLedgerEntry>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val o = obj.optJSONObject(id) ?: continue
            if (!ShareIds.isValid(id)) continue
            out[id] = ShareLedgerEntry(
                scope = o.optString("scope", ""),
                sid = o.optString("sid", ""),
                at = o.optLong("at", 0L),
            )
        }
        return out
    }

    fun isApplied(shareId: String): Boolean = entries().containsKey(shareId)

    fun entry(shareId: String): ShareLedgerEntry? = entries()[shareId]

    fun count(): Int = entries().size

    /** Writes the ledger entry (max [MAX_ENTRIES], oldest evicted) and verifies it reads back. */
    fun record(shareId: String, scope: String, sid: String, at: Long = now()): Boolean {
        if (!ShareIds.isValid(shareId)) return false
        val map = LinkedHashMap(entries())
        map[shareId] = ShareLedgerEntry(scope, sid, at)
        val trimmed = if (map.size > MAX_ENTRIES) {
            map.entries.sortedBy { it.value.at }.takeLast(MAX_ENTRIES).associateTo(LinkedHashMap()) { it.key to it.value }
        } else map
        val obj = org.json.JSONObject()
        for ((id, e) in trimmed) {
            obj.put(id, org.json.JSONObject().put("scope", e.scope).put("sid", e.sid).put("at", e.at))
        }
        store.put(KEY, obj.toString())
        return isApplied(shareId)
    }

    companion object {
        const val KEY = "hermes.share.applied.v1"
        const val MAX_ENTRIES = 60
    }
}

sealed interface ShareApplyOutcome {
    /** Draft written and persisted, ledger recorded, pending item ACKed. */
    data object Applied : ShareApplyOutcome

    /** shareId already in the ledger: only ACKed, draft left untouched. */
    data object AlreadyApplied : ShareApplyOutcome

    data class Failed(val message: String) : ShareApplyOutcome
}

class ShareApplier(
    private val pending: PendingShareStore,
    private val ledger: ShareLedger,
    private val drafts: DraftStore,
) {

    /**
     * Applies [shareId] to a target session (or "__new__" for an unbound draft):
     * existing draft kept, shared text appended, read-back verified, ledger written, then ACK.
     */
    fun apply(shareId: String, hostId: String, profile: String, sessionId: String): ShareApplyOutcome {
        if (!ShareIds.isValid(shareId)) return ShareApplyOutcome.Failed("分享 ID 无效")
        if (hostId.isBlank() || sessionId.isBlank()) return ShareApplyOutcome.Failed("目标会话无效")
        if (ledger.isApplied(shareId)) {
            pending.ack(shareId)
            return ShareApplyOutcome.AlreadyApplied
        }
        val share = pending.find(shareId) ?: return ShareApplyOutcome.Failed("分享内容已不存在")
        val existing = drafts.load(hostId, profile, sessionId)
        val merged = appendDraft(existing, share.text)
        try {
            drafts.save(hostId, profile, sessionId, merged)
        } catch (e: Exception) {
            return ShareApplyOutcome.Failed("写入草稿失败：${e.message ?: "存储不可用"}")
        }
        val persisted = try {
            drafts.load(hostId, profile, sessionId)
        } catch (e: Exception) {
            return ShareApplyOutcome.Failed("读取草稿校验失败")
        }
        if (persisted != merged) return ShareApplyOutcome.Failed("草稿写入后校验失败，请重试")
        val recorded = try {
            ledger.record(shareId, "$hostId:$profile", sessionId)
        } catch (e: Exception) {
            false
        }
        if (!recorded) {
            // Roll back so a retry does not append the same text twice.
            runCatching { drafts.save(hostId, profile, sessionId, existing) }
            return ShareApplyOutcome.Failed("分享账本写入失败，请重试")
        }
        pending.ack(shareId)
        return ShareApplyOutcome.Applied
    }

    companion object {
        const val NEW_SESSION_DRAFT = "__new__"

        /** Existing draft preserved verbatim; shared text appended at the end. */
        fun appendDraft(existing: String, text: String): String {
            if (existing.isEmpty()) return text
            val sep = when {
                existing.endsWith("\n\n") -> ""
                existing.endsWith("\n") -> "\n"
                else -> "\n\n"
            }
            return existing + sep + text
        }
    }
}
