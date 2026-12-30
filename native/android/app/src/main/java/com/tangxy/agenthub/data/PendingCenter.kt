package com.tangxy.agenthub.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class PendingTask(
    val hostId: String,
    val profile: String,
    val sessionId: String,
    val sessionTitle: String,
    val card: PendingCard,
)

/**
 * In-memory bridge between gateway events / a live ChatScreen (which owns the ChatStore) and the
 * Todo tab. Keyed by host + profile + session so the same session id under another profile never
 * overwrites an entry.
 */
class PendingCenter {
    private data class Entry(
        val hostId: String,
        val profile: String,
        val sessionId: String,
        val title: String,
        val cards: List<PendingCard>,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision

    private fun keyOf(hostId: String, profile: String, sessionId: String) =
        "$hostId|$profile|$sessionId"

    private fun bump() {
        _revision.value = _revision.value + 1
    }

    @Synchronized
    fun update(hostId: String, profile: String, sessionId: String, title: String, cards: List<PendingCard>) {
        val key = keyOf(hostId, profile, sessionId)
        if (cards.isEmpty()) {
            if (entries.remove(key) != null) bump()
        } else {
            entries[key] = Entry(hostId, profile, sessionId, title, cards.toList())
            bump()
        }
    }

    /** Adds a background card without dropping other cards already known for that session. */
    @Synchronized
    fun addCard(hostId: String, profile: String, sessionId: String, title: String, card: PendingCard) {
        if (hostId.isBlank() || sessionId.isBlank()) return
        val key = keyOf(hostId, profile, sessionId)
        val existing = entries[key]
        if (existing != null && existing.cards.any { it.key == card.key }) return
        val cards = (existing?.cards ?: emptyList()) + card
        val t = title.ifBlank { existing?.title ?: "会话" }
        entries[key] = Entry(hostId, profile, sessionId, t, cards)
        bump()
    }

    /** Removes settled cards for a background session. */
    @Synchronized
    fun settle(hostId: String, profile: String, sessionId: String, ids: Set<String>) {
        if (ids.isEmpty()) return
        val key = keyOf(hostId, profile, sessionId)
        val existing = entries[key] ?: return
        val remaining = existing.cards.filterNot {
            it.key in ids || (it.promptId != null && it.promptId in ids) || (it.requestId != null && it.requestId in ids)
        }
        if (remaining.size == existing.cards.size) return
        if (remaining.isEmpty()) entries.remove(key) else entries[key] = existing.copy(cards = remaining)
        bump()
    }

    @Synchronized
    fun clear(hostId: String, sessionId: String) {
        val it = entries.entries.iterator()
        var changed = false
        while (it.hasNext()) {
            val e = it.next().value
            if (e.hostId == hostId && e.sessionId == sessionId) {
                it.remove()
                changed = true
            }
        }
        if (changed) bump()
    }

    @Synchronized
    fun all(): List<PendingTask> {
        val out = ArrayList<PendingTask>()
        for (entry in entries.values) {
            for (card in entry.cards) {
                out.add(PendingTask(entry.hostId, entry.profile, entry.sessionId, entry.title, card))
            }
        }
        return out
    }

    @Synchronized
    fun count(): Int = entries.values.sumOf { it.cards.size }
}
