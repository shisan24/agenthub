package com.tangxy.agenthub.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Outcome of a revoke attempt, deciding what the device screen does next. */
enum class RevokeEffect { SelfRevoked, RemovedOther, Failed }

/** Pure device-list helpers shared by the device screen and unit tests. */
object DeviceAdmin {
    const val HUB_DEVICE_COOKIE = "hermes_hub_device"

    /** Short display id: first [keep] chars plus an ellipsis when truncated. */
    fun shortId(id: String, keep: Int = 8): String {
        val t = id.trim()
        if (t.length <= keep) return t
        return t.take(keep) + "…"
    }

    /**
     * True when the server returned only this device (non-admin / mobile clients only see
     * themselves); the screen then shows "其他设备请在电脑上管理".
     */
    fun isSelfOnly(devices: List<DeviceInfo>): Boolean =
        devices.size == 1 && devices.first().self

    /** Self revoke ends the local session (clear cookie, stop WS, back to hosts); others reload. */
    fun revokeEffect(device: DeviceInfo, revoked: Boolean): RevokeEffect = when {
        !revoked -> RevokeEffect.Failed
        device.self -> RevokeEffect.SelfRevoked
        else -> RevokeEffect.RemovedOther
    }

    /** Formats epoch millis as `yyyy-MM-dd HH:mm`; 0/invalid renders as an em dash. */
    fun formatTime(epochMillis: Long, zone: TimeZone = TimeZone.getDefault()): String {
        if (epochMillis <= 0L) return "—"
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        fmt.timeZone = zone
        return fmt.format(Date(epochMillis))
    }
}
