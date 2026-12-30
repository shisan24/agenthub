package com.tangxy.agenthub.data

sealed interface DraftMigration {
    /** No `__new__` draft existed. */
    data object None : DraftMigration

    /** Draft copied to the new session, verified, then removed from `__new__`. */
    data class Migrated(val text: String) : DraftMigration

    /** Write/verify failed; `__new__` draft is kept so nothing is lost. */
    data object Failed : DraftMigration
}

object DraftMigrator {
    const val NEW_DRAFT = "__new__"

    /**
     * Moves the `__new__` draft (written by M4 share-new-target) into [sessionId].
     * Reads back to verify, only then removes `__new__`. On any failure the `__new__`
     * draft is kept intact (no data loss) and the caller does not auto-send anything.
     */
    fun migrateNewDraft(drafts: DraftStore, hostId: String, profile: String, sessionId: String): DraftMigration {
        if (sessionId.isBlank() || sessionId == NEW_DRAFT) return DraftMigration.Failed
        val pending = try {
            drafts.load(hostId, profile, NEW_DRAFT)
        } catch (e: Exception) {
            return DraftMigration.Failed
        }
        if (pending.isEmpty()) return DraftMigration.None
        val existing = try {
            drafts.load(hostId, profile, sessionId)
        } catch (e: Exception) {
            return DraftMigration.Failed
        }
        val merged = if (existing.isEmpty()) pending else ShareApplier.appendDraft(existing, pending)
        try {
            drafts.save(hostId, profile, sessionId, merged)
        } catch (e: Exception) {
            return DraftMigration.Failed
        }
        val verified = try {
            drafts.load(hostId, profile, sessionId)
        } catch (e: Exception) {
            return DraftMigration.Failed
        }
        if (verified != merged) return DraftMigration.Failed
        return try {
            drafts.clear(hostId, profile, NEW_DRAFT)
            if (drafts.load(hostId, profile, NEW_DRAFT).isNotEmpty()) {
                DraftMigration.Failed
            } else {
                DraftMigration.Migrated(merged)
            }
        } catch (e: Exception) {
            DraftMigration.Failed
        }
    }
}
