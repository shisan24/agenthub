package com.tangxy.agenthub.net

import com.tangxy.agenthub.data.HealthJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class LocalAddress(val iface: String, val ip: String, val isWifi: Boolean)

data class ScanCandidate(val url: String, val ip: String, val name: String)

data class ScanPlan(val prefixes: List<String>, val targets: List<String>, val hint: String?)

sealed class ScanResult {
    data class Candidates(val items: List<ScanCandidate>, val hint: String?) : ScanResult()
    data class Empty(val hint: String?) : ScanResult()
    data class NoNetwork(val message: String) : ScanResult()
}

/**
 * Native LAN discovery: /24 prefixes from local private IPv4 addresses, probe
 * http://<ip>:9119/hub/health with 32 concurrent requests, ~700ms per probe,
 * total budget 6s, cancellable. Only /hub/health is ever sent to candidate hosts.
 */
class LanScanner(
    private val client: OkHttpClient = createScanClient(),
    private val addressesProvider: () -> List<LocalAddress> = { enumerateLocalAddresses() },
    private val networkAvailable: () -> Boolean = { true },
) {

    suspend fun scan(progress: (Int) -> Unit = {}): ScanResult {
        if (!networkAvailable()) {
            return ScanResult.NoNetwork("未连接 WiFi 或局域网，无法扫描，请手动输入电脑地址")
        }
        val addresses = addressesProvider()
        val plan = buildScanPlan(addresses)
            ?: return ScanResult.NoNetwork("未连接 WiFi 或局域网，无法扫描，请手动输入电脑地址")

        val found = Collections.synchronizedList(ArrayList<ScanCandidate>())
        val semaphore = Semaphore(PARALLELISM)
        var completed = 0
        withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
            coroutineScope {
                plan.targets.forEach { ip ->
                    launch {
                        semaphore.withPermit {
                            val candidate = probe(ip)
                            if (candidate != null) found.add(candidate)
                            completed += 1
                            progress(completed)
                        }
                    }
                }
            }
        }
        val items = dedupeAndSort(found.toList())
        return if (items.isEmpty()) ScanResult.Empty(plan.hint) else ScanResult.Candidates(items, plan.hint)
    }

    private suspend fun probe(ip: String): ScanCandidate? = suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url("http://$ip:$HUB_PORT/hub/health")
            .get()
            .header("Accept", "application/json")
            .build()
        val call = client.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val candidate = try {
                    response.use { r ->
                        if (r.code == 200) parseProbeResponse(ip, r.body?.string()) else null
                    }
                } catch (e: Exception) {
                    null
                }
                if (cont.isActive) cont.resume(candidate)
            }
        })
    }

    companion object {
        const val HUB_PORT = 9119
        const val PARALLELISM = 32
        const val PROBE_TIMEOUT_MS = 700L
        const val TOTAL_TIMEOUT_MS = 6000L

        private val WIFI_RE = Regex("(?i)(wlan|wifi|wi-fi|^wl)")
        private val CELLULAR_RE = Regex("(?i)(rmnet|ccmni|pdp|wwan|clat|dummy)")

        fun createScanClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(PROBE_TIMEOUT_MS * 2, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .build()

        /** RFC1918 private IPv4 only. */
        fun isPrivateIpv4(ip: String): Boolean {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return false
            val nums = parts.map { p -> p.toIntOrNull()?.takeIf { it in 0..255 } ?: return false }
            val a = nums[0]
            val b = nums[1]
            return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }

        fun subnetPrefix24(ip: String): String? {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            if (parts.any { p -> p.toIntOrNull()?.let { it in 0..255 } != true }) return null
            return "${parts[0]}.${parts[1]}.${parts[2]}"
        }

        fun buildScanPlan(addresses: List<LocalAddress>): ScanPlan? {
            val privateAddrs = addresses.filter { isPrivateIpv4(it.ip) }
            if (privateAddrs.isEmpty()) return null
            val wifi = privateAddrs.filter { it.isWifi }
            val nonCellular = privateAddrs.filterNot { CELLULAR_RE.containsMatchIn(it.iface) }
            val chosen = when {
                wifi.isNotEmpty() -> wifi
                nonCellular.isNotEmpty() -> nonCellular
                else -> privateAddrs
            }
            val hint = if (wifi.isEmpty()) "未检测到 WiFi，正在通过当前局域网地址扫描" else null
            val ownIps = addresses.map { it.ip }.toSet()
            val prefixes = chosen.mapNotNull { subnetPrefix24(it.ip) }.distinct().sortedWith(prefixComparator)
            val targets = prefixes.flatMap { prefix -> (1..254).map { "$prefix.$it" } }
                .filter { it !in ownIps }
                .distinct()
            if (prefixes.isEmpty() || targets.isEmpty()) return null
            return ScanPlan(prefixes = prefixes, targets = targets, hint = hint)
        }

        /** Accepts a probe response only when /hub/health returned ok===true && hub===true. */
        fun parseProbeResponse(ip: String, body: String?): ScanCandidate? {
            val health = HealthJson.parse(body) ?: return null
            val name = health.machine.trim().ifEmpty { "AgentHub Hub" }
            return ScanCandidate(url = "http://$ip:$HUB_PORT", ip = ip, name = name)
        }

        fun dedupeAndSort(items: List<ScanCandidate>): List<ScanCandidate> =
            items.distinctBy { it.ip }.sortedWith(compareBy({ ipSortKey(it.ip) }, { it.ip }))

        fun isWifiInterface(name: String): Boolean = WIFI_RE.containsMatchIn(name)

        fun enumerateLocalAddresses(): List<LocalAddress> {
            val result = ArrayList<LocalAddress>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
            for (iface in Collections.list(interfaces)) {
                try {
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name ?: ""
                    val display = iface.displayName ?: name
                    val wifi = isWifiInterface(name) || isWifiInterface(display)
                    for (addr in Collections.list(iface.inetAddresses)) {
                        if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                        val host = addr.hostAddress ?: continue
                        if (!isPrivateIpv4(host)) continue
                        result.add(LocalAddress(iface = name, ip = host, isWifi = wifi))
                    }
                } catch (_: Exception) {
                    // unreadable interface: ignore
                }
            }
            return result.distinctBy { it.ip }
        }

        private fun ipSortKey(ip: String): Long {
            val parts = ip.split('.').mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..255 } }
            if (parts.size != 4) return Long.MAX_VALUE
            return (parts[0].toLong() shl 24) or (parts[1].toLong() shl 16) or
                (parts[2].toLong() shl 8) or parts[3].toLong()
        }

        private val prefixComparator = Comparator<String> { a, b ->
            ipSortKey("$a.0").compareTo(ipSortKey("$b.0"))
        }
    }
}
