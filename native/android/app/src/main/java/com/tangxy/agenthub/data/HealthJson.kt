package com.tangxy.agenthub.data

import org.json.JSONObject

object HealthJson {
    /**
     * Parses GET /hub/health and accepts only a confirmed AgentHub Hub:
     * both ok === true and hub === true are required.
     */
    fun parse(body: String?): HealthInfo? {
        if (body.isNullOrBlank()) return null
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val ok = (o.opt("ok") as? Boolean) ?: false
        val hub = (o.opt("hub") as? Boolean) ?: false
        if (!ok || !hub) return null
        return HealthInfo(
            ok = ok,
            hub = hub,
            name = o.optString("name", ""),
            version = o.optString("version", ""),
            machine = o.optString("machine", ""),
        )
    }
}
