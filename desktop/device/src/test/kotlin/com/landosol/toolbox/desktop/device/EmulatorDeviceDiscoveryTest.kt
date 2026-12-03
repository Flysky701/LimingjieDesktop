package com.landosol.toolbox.desktop.device

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class EmulatorDeviceDiscoveryTest {
    @Test fun vendorFailureAndTimeoutLeaveOtherVendorsDiscoverable() = runTest {
        val notices = EmulatorDeviceDiscovery.registerVendors(listOf(
            "MuMu" to { error("unavailable") },
            "雷电" to { awaitCancellation() },
            "蓝叠" to { listOf("BlueStacks notice") },
        ), timeoutMillis = 100)
        assertEquals(3, notices.size)
        assertTrue(notices[0].contains("MuMu"))
        assertTrue(notices[1].contains("雷电"))
        assertEquals("BlueStacks notice", notices[2])
    }

    @Test fun registrationRepairsOfflineAliasesAndChecksThatConnectionsBecomeOnline() = runTest {
        val firstListing = """
            localhost:5555 offline
            127.0.0.1:5557 device
        """.trimIndent()
        val finalListing = """
            127.0.0.1:5555 device
            127.0.0.1:5557 device
            127.0.0.1:5559 offline
        """.trimIndent()
        val adb = FakeAdb()
        var listings = 0
        adb.handler = { call ->
            when (call.arguments) {
                listOf("devices", "-l") -> FakeAdb.success(if (listings++ == 0) firstListing else finalListing)
                listOf("connect", "127.0.0.1:5561") -> AdbResult.Failure(AdbFailureKind.ConnectionRefused, "connection refused")
                else -> FakeAdb.success("ADB accepted the request")
            }
        }
        val endpoints = setOf("127.0.0.1:5555", "127.0.0.1:5557", "127.0.0.1:5559", "127.0.0.1:5561")
        val notices = EmulatorDeviceDiscovery.registerEndpoints("雷电", endpoints, "ADB setup", adb, {})
        assertEquals(listOf("devices -l", "disconnect localhost:5555", "connect 127.0.0.1:5555",
            "connect 127.0.0.1:5559", "connect 127.0.0.1:5561", "devices -l"),
            adb.calls.map { it.arguments.joinToString(" ") })
        assertEquals(2, notices.size)
        assertTrue(notices.all { "ADB setup" in it })
    }
}
