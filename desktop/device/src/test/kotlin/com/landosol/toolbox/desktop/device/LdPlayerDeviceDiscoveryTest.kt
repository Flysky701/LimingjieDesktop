package com.landosol.toolbox.desktop.device

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LdPlayerDeviceDiscoveryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun list2MapsBootedAndStartingInstancesAndIgnoresStoppedOrInvalidRows() {
        val rows = """
            0,雷电,89076,262094,1,4236,4212
            1,正在启动,89076,262094,0,4237,-1,1280,720,240
            2,关闭,0,0,0,-1,-1
            3,标题,有逗号,0,0,1,-1,4211,1920,1080,320
            29990,最后一个合法端口,0,0,1,44,45
            29991,溢出端口,0,0,1,44,45
            4,格式错误,0,1,2
        """.trimIndent()
        assertEquals(
            listOf("127.0.0.1:5555", "127.0.0.1:5557", "127.0.0.1:5561", "127.0.0.1:65535"),
            LdPlayerDeviceDiscovery.runningInstances("\uFEFF$rows").map { it.endpoint },
        )
    }

    @Test fun localAdbSettingRecognizesDisabledLocalAndUnreadableConfig() {
        assertEquals(false, LdPlayerDeviceDiscovery.localAdbEnabled("""{"basicSettings.adbDebug":0}"""))
        assertEquals(false, LdPlayerDeviceDiscovery.localAdbEnabled("""{"basicSettings.adbDebug":2}"""))
        assertEquals(true, LdPlayerDeviceDiscovery.localAdbEnabled("""{"basicSettings.adbDebug":1}"""))
        assertNull(LdPlayerDeviceDiscovery.localAdbEnabled("{broken"))
        assertNull(LdPlayerDeviceDiscovery.localAdbEnabled("{}"))
    }

    @Test fun findsConsoleFromPlayerVmAncestorOrRegisteredInstallDirectory() {
        val player = folder.newFolder("custom-player").toPath()
        val registered = folder.newFolder("registered-player").toPath()
        val processConsole = java.nio.file.Files.createFile(player.resolve("ldconsole.exe"))
        val registeredConsole = java.nio.file.Files.createFile(registered.resolve("ldconsole.exe"))
        val commands = listOf(player.resolve("dnplayer.exe"), player.resolve("vm/LdVBoxHeadless.exe"))
        assertEquals(listOf(processConsole, registeredConsole),
            LdPlayerDeviceDiscovery.candidateManagers(commands, listOf(registered, player)))
    }
}
