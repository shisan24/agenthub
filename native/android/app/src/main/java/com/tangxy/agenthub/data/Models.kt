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
    val archived: Boolean = false,
    val profile: String = "",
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
    val deviceId: String? = null,
    val expiresAt: Long = 0L,
)

/** Result of POST /hub/pair: `{"ok":true,"device":{"id","name"}}`. */
data class PairInfo(
    val deviceId: String,
    val deviceName: String,
)

/**
 * Row from GET /hub/devices. Timestamps are epoch milliseconds (0 when the server omits them,
 * e.g. legacy devices with no expiry); `self` marks the device that issued the request.
 */
data class DeviceInfo(
    val id: String,
    val name: String,
    val created: Long = 0L,
    val lastSeen: Long = 0L,
    val expires: Long = 0L,
    val self: Boolean = false,
)

/** Fence values for PATCH/DELETE /api/sessions/{id}; either field may be absent. */
data class MutationSnapshot(
    val revision: Int? = null,
    val generation: Int? = null,
)
