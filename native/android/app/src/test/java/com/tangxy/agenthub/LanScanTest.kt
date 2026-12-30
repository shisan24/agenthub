package com.tangxy.agenthub

import com.tangxy.agenthub.net.LanScanner
import com.tangxy.agenthub.net.LocalAddress
import com.tangxy.agenthub.net.ScanCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanScanTest {

    @Test
    fun isPrivateIpv4_acceptsOnlyRfc1918() {
        assertTrue(LanScanner.isPrivateIpv4("10.0.0.1"))
        assertTrue(LanScanner.isPrivateIpv4("10.255.255.254"))
        assertTrue(LanScanner.isPrivateIpv4("172.16.0.1"))
        assertTrue(LanScanner.isPrivateIpv4("172.31.255.254"))
        assertTrue(LanScanner.isPrivateIpv4("192.168.0.1"))
        assertTrue(LanScanner.isPrivateIpv4("192.168.1.10"))

        assertFalse(LanScanner.isPrivateIpv4("172.15.0.1"))
        assertFalse(LanScanner.isPrivateIpv4("172.32.0.1"))
        assertFalse(LanScanner.isPrivateIpv4("127.0.0.1"))
        assertFalse(LanScanner.isPrivateIpv4("169.254.1.1"))
        assertFalse(LanScanner.isPrivateIpv4("8.8.8.8"))
        assertFalse(LanScanner.isPrivateIpv4("192.168.1"))
        assertFalse(LanScanner.isPrivateIpv4("192.168.1.300"))
        assertFalse(LanScanner.isPrivateIpv4("not-an-ip"))
    }

    @Test
    fun subnetPrefix24_extractsFirstThreeOctets() {
        assertEquals("192.168.1", LanScanner.subnetPrefix24("192.168.1.57"))
        assertEquals("10.0.2", LanScanner.subnetPrefix24("10.0.2.15"))
        assertNull(LanScanner.subnetPrefix24("bad"))
        assertNull(LanScanner.subnetPrefix24("1.2.3.999"))
    }

    @Test
    fun buildScanPlan_prefersWifiAndSkipsOwnIp() {
        val addresses = listOf(
            LocalAddress("rmnet0", "10.11.12.13", isWifi = false),
            LocalAddress("wlan0", "192.168.1.57", isWifi = true),
            LocalAddress("lo", "127.0.0.1", isWifi = false),
        )
        val plan = LanScanner.buildScanPlan(addresses)
        assertNotNull(plan)
        assertEquals(listOf("192.168.1"), plan!!.prefixes)
        assertEquals(253, plan.targets.size)
        assertFalse(plan.targets.contains("192.168.1.57"))
        assertTrue(plan.targets.contains("192.168.1.1"))
        assertTrue(plan.targets.contains("192.168.1.254"))
        assertNull(plan.hint)
    }

    @Test
    fun buildScanPlan_fallsBackToNonCellularAndSetsHint() {
        val addresses = listOf(
            LocalAddress("rmnet_data0", "10.11.12.13", isWifi = false),
            LocalAddress("eth0", "10.0.2.15", isWifi = false),
        )
        val plan = LanScanner.buildScanPlan(addresses)
        assertNotNull(plan)
        assertEquals(listOf("10.0.2"), plan!!.prefixes)
        assertEquals(253, plan.targets.size)
        assertTrue(plan.targets.contains("10.0.2.2"))
        assertFalse(plan.targets.contains("10.0.2.15"))
        assertNotNull(plan.hint)
        assertTrue(plan.hint!!.contains("WiFi"))
    }

    @Test
    fun buildScanPlan_dedupesAddressesInSameSubnet() {
        val addresses = listOf(
            LocalAddress("wlan0", "192.168.1.10", isWifi = true),
            LocalAddress("wlan1", "192.168.1.11", isWifi = true),
        )
        val plan = LanScanner.buildScanPlan(addresses)
        assertNotNull(plan)
        assertEquals(1, plan!!.prefixes.size)
        assertEquals(252, plan.targets.size)
        assertEquals(252, plan.targets.distinct().size)
    }

    @Test
    fun buildScanPlan_returnsNullWithoutPrivateAddresses() {
        assertNull(LanScanner.buildScanPlan(emptyList()))
        assertNull(LanScanner.buildScanPlan(listOf(LocalAddress("wlan0", "8.8.8.8", isWifi = true))))
        assertNull(LanScanner.buildScanPlan(listOf(LocalAddress("lo", "127.0.0.1", isWifi = false))))
    }

    @Test
    fun parseProbeResponse_requiresOkAndHubTrue() {
        val body = "{\"ok\":true,\"name\":\"hermes-hub\",\"version\":\"0.1.2\",\"hub\":true,\"machine\":\"办公室电脑\"}"
        val candidate = LanScanner.parseProbeResponse("192.168.1.10", body)
        assertNotNull(candidate)
        assertEquals("http://192.168.1.10:9119", candidate!!.url)
        assertEquals("192.168.1.10", candidate.ip)
        assertEquals("办公室电脑", candidate.name)

        assertNull(LanScanner.parseProbeResponse("192.168.1.10", "{\"ok\":true,\"hub\":false}"))
        assertNull(LanScanner.parseProbeResponse("192.168.1.10", "{\"ok\":false,\"hub\":true}"))
        assertNull(LanScanner.parseProbeResponse("192.168.1.10", "{\"ok\":\"true\",\"hub\":true}"))
        assertNull(LanScanner.parseProbeResponse("192.168.1.10", "{}"))
        assertNull(LanScanner.parseProbeResponse("192.168.1.10", null))
        assertNull(LanScanner.parseProbeResponse("192.168.1.10", "<html>router login</html>"))
    }

    @Test
    fun parseProbeResponse_fallsBackToIpWhenMachineBlank() {
        val candidate = LanScanner.parseProbeResponse("10.0.2.2", "{\"ok\":true,\"hub\":true,\"machine\":\"\"}")
        assertNotNull(candidate)
        assertEquals("AgentHub Hub", candidate!!.name)
        assertEquals("http://10.0.2.2:9119", candidate.url)
    }

    @Test
    fun dedupeAndSort_ordersNumericallyAndDropsDuplicates() {
        val list = listOf(
            ScanCandidate("http://192.168.1.10:9119", "192.168.1.10", "B"),
            ScanCandidate("http://192.168.1.2:9119", "192.168.1.2", "A"),
            ScanCandidate("http://192.168.1.10:9119", "192.168.1.10", "B2"),
            ScanCandidate("http://10.0.2.2:9119", "10.0.2.2", "C"),
        )
        val sorted = LanScanner.dedupeAndSort(list)
        assertEquals(listOf("10.0.2.2", "192.168.1.2", "192.168.1.10"), sorted.map { it.ip })
    }

    @Test
    fun wifiInterfaceDetection() {
        assertTrue(LanScanner.isWifiInterface("wlan0"))
        assertTrue(LanScanner.isWifiInterface("Wi-Fi"))
        assertTrue(LanScanner.isWifiInterface("wl0"))
        assertFalse(LanScanner.isWifiInterface("rmnet0"))
        assertFalse(LanScanner.isWifiInterface("eth0"))
    }
}
