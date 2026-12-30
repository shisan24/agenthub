package com.tangxy.agenthub.data

data class HostEntry(
    val id: String,
    val name: String,
    val url: String,
    val username: String = "",
    val profile: String = "default",
    val lastUsed: Long = 0L,
)

data class SessionItem(
    val id: String,
    val title: String,
    val lastActiveAt: Long,
    val messageCount: Int = 0,
    val running: Boolean = false,
    val pinned: Boolean = false,
    val preview: String = "",
    val cwd: String = "",
)

data class HealthInfo(
    val ok: Boolean,
    val hub: Boolean,
    val name: String,
    val version: String,
    val machine: String,
)

data class MeInfo(
    val paired: Boolean,
    val deviceName: String? = null,
)

/** Fence values for PATCH/DELETE /api/sessions/{id}; either field may be absent. */
data class MutationSnapshot(
    val revision: Int? = null,
    val generation: Int? = null,
)
