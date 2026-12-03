package com.landosol.toolbox.desktop.device

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

class BlueStacksDeviceDiscoveryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun commandLineInstanceIsExactAndSupportsQuotedArguments() {
        assertEquals("Pie64_1", BlueStacksDeviceDiscovery.instanceName(""""C:\Program Files\BlueStacks_nxt\HD-Player.exe" --instance "Pie64_1" --cmd launch"""))
        assertEquals("Rvc64", BlueStacksDeviceDiscovery.instanceName("HD-Player.exe --instance=Rvc64"))
        assertNull(BlueStacksDeviceDiscovery.instanceName("HD-Player.exe --instance-name Nougat32"))
    }

    @Test fun runningInstancesUseTheirOwnEditionAndSkipDisabledOrInvalidPorts() {
        val global = config("BlueStacks_nxt")
        val china = config("BlueStacks_cn")
        val bgp = config("BlueStacks_bgp64")
        val result = BlueStacksDeviceDiscovery.discover(
            listOf(player(global, "Pie64"), player(china, "Pie64"), player(china, "Rvc64"), player(bgp, "Pie64")),
            mapOf(
                global to BlueStacksDeviceDiscovery.instances("""
                    bst.instance.Pie64.status.adb_port="5565"
                    bst.instance.Pie64_1.status.adb_port="5575"
                """.trimIndent()),
                china to BlueStacksDeviceDiscovery.instances("""
                    bst.instance.Pie64.status.adb_port="5555"
                    bst.instance.Pie64.enable_adb_access="0"
                    bst.instance.Rvc64.status.adb_port=""
                """.trimIndent()),
                bgp to BlueStacksDeviceDiscovery.instances("""
                    bst.enable_adb_access="0"
                    bst.instance.Pie64.status.adb_port="5595"
                """.trimIndent()),
            ),
        )
        assertEquals(setOf("127.0.0.1:5565"), result.endpoints)
        assertEquals(2, result.notices.size)
        assertTrue(result.notices.all { "Android 调试桥" in it })
        assertNull(BlueStacksDeviceDiscovery.instances("""bst.instance.Pie64.status.adb_port="65536"""").single().port)
    }

    @Test fun missingCommandLineOnlyUsesUnambiguousRemainingInstance() {
        val global = config("BlueStacks_nxt")
        val config = mapOf(global to BlueStacksDeviceDiscovery.instances("""
            bst.instance.Pie64.status.adb_port="5565"
            bst.instance.Pie64_1.status.adb_port="5567"
        """.trimIndent()))
        assertTrue(BlueStacksDeviceDiscovery.discover(listOf(player(global, null)), config).endpoints.isEmpty())
        assertTrue(BlueStacksDeviceDiscovery.discover(listOf(player(global, "missing")), config).endpoints.isEmpty())
        val result = BlueStacksDeviceDiscovery.discover(listOf(player(global, "Pie64"), player(global, null)), config)
        assertEquals(setOf("127.0.0.1:5565", "127.0.0.1:5567"), result.endpoints)
        assertTrue(result.notices.isEmpty())
    }

    @Test fun configurationFilesComeFromProgramDataAndBothRegisteredDirectoryValues() {
        val defaultRoot = folder.newFolder("ProgramData", "BlueStacks_nxt").toPath()
        val dataDir = folder.newFolder("data").toPath()
        val userDefined = folder.newFolder("custom", "BlueStacks_bgp64").toPath()
        val installDir = folder.newFolder("install").toPath()
        val files = listOf(defaultRoot, dataDir, userDefined).map { java.nio.file.Files.createFile(it.resolve("bluestacks.conf")) }
        val configs = BlueStacksDeviceDiscovery.candidateConfigs(defaultRoot.parent, mapOf(
            "BlueStacks_cn" to listOf(mapOf("DataDir" to dataDir.toString(), "InstallDir" to installDir.toString())),
            "BlueStacks_bgp64" to listOf(mapOf("UserDefinedDir" to userDefined.parent.toString())),
        ))
        assertEquals(files.toSet(), configs.map { it.path }.toSet())
        val china = configs.single { it.path == files[1] }
        assertEquals(listOf(installDir), china.installDirectories)
        val known = BlueStacksDeviceDiscovery.Instance("Pie64", 5565, true)
        val other = BlueStacksDeviceDiscovery.Instance("Pie64", 5567, true)
        val result = BlueStacksDeviceDiscovery.discover(
            listOf(BlueStacksDeviceDiscovery.Player(installDir.resolve("HD-Player.exe"), "Pie64")),
            mapOf(china to listOf(known), configs.first { it.path == files[0] } to listOf(other)),
        )
        assertEquals(setOf("127.0.0.1:5565"), result.endpoints)
    }

    private fun config(edition: String) = BlueStacksDeviceDiscovery.ConfigFile(edition, Path.of(edition, "bluestacks.conf"))
    private fun player(config: BlueStacksDeviceDiscovery.ConfigFile, name: String?) =
        BlueStacksDeviceDiscovery.Player(Path.of(config.edition, "HD-Player.exe"), name)
}
