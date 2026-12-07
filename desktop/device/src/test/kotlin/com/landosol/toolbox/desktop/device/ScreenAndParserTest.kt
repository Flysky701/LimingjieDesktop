package com.landosol.toolbox.desktop.device

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.xml.sax.SAXException

class ScreenAndParserTest {
    @Test fun benchmarkUsesTheFasterStableModeWhenRawHasLongStalls() {
        val png = CaptureTiming(CaptureMode.Png, 468, 497)
        val raw = CaptureTiming(CaptureMode.Raw, 264, 1483)
        assertEquals(png, ScreenCapturer.selectCaptureTiming(listOf(raw, png)))
        val stableRaw = raw.copy(p95Millis = 342)
        assertEquals(stableRaw, ScreenCapturer.selectCaptureTiming(listOf(stableRaw, png)))
        assertEquals(raw, ScreenCapturer.selectCaptureTiming(listOf(raw)))
    }

    @Test fun rawAllHeadersAndFormats() {
        for (header in listOf(12, 16)) for (format in listOf(1, 2, 5)) {
            val frame = ScreenCapturer.decodeRaw(FakeAdb.raw(header, format), 42)
            assertEquals(2, frame.width); assertEquals(1, frame.height); assertEquals(42L, frame.timestampMillis)
            val expected = when (format) { 2 -> 0xff112233.toInt(); 5 -> 0x44332211; else -> 0x44112233 }
            assertEquals("header=$header format=$format", expected, frame.pixels[0])
        }
    }
    @Test fun rawRejectsTruncationFormatAndInvalidDimensions() {
        assertThrows(DeviceOperationException::class.java) { ScreenCapturer.decodeRaw(FakeAdb.raw().copyOf(15)) }
        assertThrows(DeviceOperationException::class.java) { ScreenCapturer.decodeRaw(FakeAdb.raw(format = 99)) }
        assertThrows(DeviceOperationException::class.java) { ScreenCapturer.decodeRaw(FakeAdb.raw().apply { this[3] = 127 }) }
    }
    @Test fun pngMatchesArgb() {
        assertArrayEquals(intArrayOf(0x44112233, 0x7f556677), ScreenCapturer.decodePng(FakeAdb.png()).pixels)
        assertThrows(DeviceOperationException::class.java) { ScreenCapturer.decodePng(byteArrayOf(1, 2)) }
    }
    @Test fun benchmarkRejectsAnyFailedModeAndUsesSeparateChannel() = runBlocking {
        val fake = FakeAdb()
        fake.handler = { if (it.arguments == listOf("exec-out", "screencap")) FakeAdb.success(FakeAdb.raw(format = 3)) else fake.default(it) }
        val (timings, selected) = ScreenCapturer(fake, "fixture").benchmark()
        assertEquals(CaptureMode.Png, selected); assertEquals(listOf(CaptureMode.Png), timings.map { it.mode })
        assertTrue(fake.calls.all { it.screenshot }); assertEquals(5, fake.calls.count { "-p" in it.arguments })
    }
    @Test fun foregroundFixturesAreLiveAndFailClosed() {
        for (version in listOf("android9", "android12")) {
            assertEquals(FakeAdb.GAME, DeviceParsers.foreground(fixture("$version/window-game.txt")))
            assertEquals(FakeAdb.GAME, DeviceParsers.foreground(fixture("$version/window-null-focus.txt")))
            assertEquals("com.android.inputmethod.latin", DeviceParsers.foreground(fixture("$version/window-inputmethod.txt")))
            assertNull(DeviceParsers.foreground(fixture("$version/window-statusbar.txt")))
            assertEquals("com.android.permissioncontroller", DeviceParsers.foreground(fixture("$version/window-dialog.txt")))
            assertEquals("com.bilibili.priconne", DeviceParsers.foreground(fixture("$version/window-channel.txt")))
        }
        assertNull(DeviceParsers.foreground("mCurrentFocus=null\nmFocusedApp=null"))
    }
    @Test fun foregroundUsesDisplayZeroRegardlessOfSectionOrder() {
        val primary = """
            Display: mDisplayId=0
              mCurrentFocus = Window{abc u0 com.bilibili.priconne}
              mFocusedApp = ActivityRecord{abc u0 com.bilibili.priconne/.Main t1}
        """.trimIndent()
        val secondary = """
            DisplayContent{def displayId=1}
              mCurrentFocus = Window{def u0 com.android.launcher/.Home}
              mFocusedApp = ActivityRecord{def u0 com.android.launcher/.Home t2}
        """.trimIndent()
        for (sections in listOf("$primary\n$secondary", "$secondary\n$primary")) {
            assertEquals("com.bilibili.priconne", DeviceParsers.foreground("$sections\nmTopFocusedDisplayId = 0"))
            assertEquals("com.bilibili.priconne", DeviceParsers.foreground("mFocusedDisplayId=0\n$sections"))
            assertEquals("com.bilibili.priconne", DeviceParsers.foreground(sections))
            assertNull(DeviceParsers.foreground("mFocusedDisplayId=1\n$sections"))
            assertNull(DeviceParsers.foreground("$sections\nmFocusedDisplayId=2"))
        }
        val gameOnSecondary = """
            mFocusedDisplayId=1
            Display #0
              mCurrentFocus=Window{abc u0 com.android.launcher/.Home}
            Display #1
              mCurrentFocus=Window{def u0 com.bilibili.priconne/.Main}
        """.trimIndent()
        assertEquals(
            DeviceParsers.ForegroundDetail(displayId = 1, reason = DeviceParsers.FocusReason.WrongDisplay),
            DeviceParsers.parseForegroundDetail(gameOnSecondary),
        )
        assertEquals("com.bilibili.priconne", DeviceParsers.parseForegroundDetail(gameOnSecondary, targetDisplayId = 1).packageName)
        assertEquals("com.android.launcher", DeviceParsers.foreground(gameOnSecondary.substringAfter('\n')))
        assertEquals("com.bilibili.priconne", DeviceParsers.foreground(primary))
        assertNull(DeviceParsers.foreground(secondary))
        assertNull(DeviceParsers.foreground("$secondary\nDisplay #2:\n mCurrentFocus=null"))
        assertNull(DeviceParsers.foreground("$secondary\nDisplay #0:\n mCurrentFocus=null"))
        assertEquals("com.bilibili.priconne", DeviceParsers.foreground("$primary\nDisplay #1:\n mCurrentFocus=null"))
    }

    @Test fun foregroundIgnoresHistoricalAnrFocusUntilTheNextLiveSection() {
        for (header in listOf("window manager last anr (dumpsys window lastanr)", "Last ANR:", "mLastAnr=")) {
            val historical = """
                $header
                mFocusedDisplayId=1
                Display #0
                  mCurrentFocus=Window{abc u0 com.android.launcher/.Home}
                  mFocusedApp=ActivityRecord{abc u0 com.android.launcher/.Home t1}
            """.trimIndent()
            val live = """
                WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
                mTopFocusedDisplayId=0
                Display #0
                  mCurrentFocus=Window{def u0 ${FakeAdb.GAME}/.Main}
                  mFocusedApp=ActivityRecord{def u0 ${FakeAdb.GAME}/.Main t2}
            """.trimIndent()
            assertNull(DeviceParsers.foreground(historical))
            assertEquals(FakeAdb.GAME, DeviceParsers.foreground("$historical\n$live"))
        }
    }

    @Test fun foregroundIgnoresAndroid12AnrDisplaySnapshotBeforeLiveFocus() {
        val live = """
            WINDOW MANAGER POLICY STATE (dumpsys window policy)
            WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
              Display: mDisplayId=0 rootTasks=5
              mCurrentFocus=Window{live u0 com.bilibili.priconne/.Main}
              mFocusedApp=ActivityRecord{live u0 com.bilibili.priconne/.Main t1}
            WINDOW MANAGER WINDOWS (dumpsys window windows)
              mTopFocusedDisplayId=0
        """.trimIndent()
        for (oldWindow in listOf("null", "Window{old u0 com.android.launcher/.Home}")) {
            val historical = """
                WINDOW MANAGER LAST ANR (dumpsys window lastanr)
                  mTopFocusedDisplayId=0
                Last ANR continued
                WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
                  Display: mDisplayId=0 rootTasks=4
                  mCurrentFocus=$oldWindow
                  mFocusedApp=ActivityRecord{old u0 com.android.launcher/.Home t2}
            """.trimIndent()
            assertEquals("com.bilibili.priconne", DeviceParsers.foreground("$historical\n$live"))
            assertNull(DeviceParsers.foreground(historical))
        }
    }

    @Test fun foregroundFallbackStaysOnTheSelectedDisplayAndRejectsUnknownWindows() {
        val focusedApp = "mFocusedApp = ActivityRecord{abc u0 com.bilibili.priconne/.Main t1}"
        val other = "Display #1\n$focusedApp"
        assertNull(DeviceParsers.foreground("mFocusedDisplayId=0\nDisplay #0\nmCurrentFocus=null\n$other"))
        assertNull(DeviceParsers.foreground("mFocusedDisplayId=0\nDisplay #0\nmCurrentFocus=null\n$other\nWINDOW MANAGER WINDOWS\n$focusedApp"))
        assertEquals("com.bilibili.priconne", DeviceParsers.foreground("displayId = 0\n mCurrentFocus = null\n$focusedApp"))
        for (title in listOf("StatusBar", "NotificationShade", "unknown title com.bilibili.priconne/.Main", "com..invalid", "com.bilibili.priconne/.Main#broken")) {
            assertNull(title, DeviceParsers.foreground("mCurrentFocus = Window{abc u0 $title}\n$focusedApp"))
        }
        assertNull(DeviceParsers.foreground("mCurrentFocus=Window{abc u0 com.bilibili.priconne}\nmCurrentFocus=Window{def u0 com.android.launcher}"))
        assertEquals("com.android.inputmethod.latin", DeviceParsers.foreground("mCurrentFocus=Window{abc u0 com.android.inputmethod.latin}\n$focusedApp"))
        assertEquals("com.android.permissioncontroller", DeviceParsers.foreground(
            "mCurrentFocus=Window{abc u0 com.android.permissioncontroller/com.android.packageinstaller.permission.ui.GrantPermissionsActivity}\n$focusedApp"
        ))
    }
    @Test fun nodesPreserveTextBoundsAndRejectExternalEntities() {
        val root = DeviceParsers.uiTree(fixture("android12/ui.xml")).single()
        assertEquals("com.bilibili.priconne", root.packageName)
        assertEquals(UiBounds(10, 20, 110, 60), root.children.single().bounds)
        assertEquals("登录", root.children.single().text)
        assertTrue(root.children.single().clickable)
        assertThrows(SAXException::class.java) { DeviceParsers.uiTree("<!DOCTYPE hierarchy [<!ENTITY xxe SYSTEM 'file:///never-read'>]><hierarchy>&xxe;</hierarchy>") }
    }
    @Test fun actualMumu12SettingsDumpPreservesTheInspectedNodes() {
        assertEquals("com.android.settings", DeviceParsers.foreground(fixture("android12-live/window-settings.txt")))
        val roots = DeviceParsers.uiTree(fixture("android12-live/ui-settings.xml"))
        fun flatten(nodes: List<UiNode>): List<UiNode> = nodes.flatMap { listOf(it) + flatten(it.children) }
        val nodes = flatten(roots)
        assertEquals(47, nodes.size)
        assertTrue(nodes.any { it.text == "声音" && it.bounds == UiBounds(108, 650, 168, 691) })
        assertTrue(nodes.any { it.text == "网络和互联网" })
        assertEquals(720 to 1280, DeviceParsers.screenSize(fixture("android12-live/display-size.txt")))
    }
    @Test fun nodeLimitsMatchUpstream() {
        val node = "<node package='p' bounds='[0,0][1,1]'/>"
        val root = DeviceParsers.uiTree("<hierarchy><node package='p' bounds='[0,0][1,1]'>${node.repeat(900)}</node></hierarchy>").single()
        assertEquals(599, root.children.size)
        val tree = DeviceParsers.uiTree("<hierarchy>" + "<node package='p' bounds='[0,0][1,1]'>".repeat(100) + "</node>".repeat(100) + "</hierarchy>").single()
        assertEquals(41, generateSequence(tree) { it.children.singleOrNull() }.count())
    }
    @Test fun discoveryAndPackageParsers() {
        assertEquals(listOf("127.0.0.1:16384", "emulator-5554"), DeviceParsers.devices("List of devices attached\n127.0.0.1:16384 device product:mumu model:MuMu_12\nemulator-5554 offline\n").map { it.serial })
        assertEquals(listOf(16384, 16416), DeviceParsers.mumuPorts("{\"0\":{\"adb_port\":16384},\"1\":{\"adb_port\":\"16416\"}}"))
        assertEquals(listOf(0), DeviceParsers.ldplayerIndices("0,雷电,1,2,1,3,4\n1,未启动,0,0,0,-1,-1"))
        assertEquals(1920 to 1080, DeviceParsers.screenSize("Physical size: 1280x720\nOverride size: 1920x1080"))
        assertEquals("/data/app/abc/base.apk", DeviceParsers.baseApk("package:/data/app/abc/split.apk\npackage:/data/app/abc/base.apk"))
        assertEquals(Triple("1.2.3", 123L, "2026-10-25 10:00:00"), DeviceParsers.packageVersion("versionCode=123 minSdk=26\nversionName=1.2.3\nlastUpdateTime=2026-10-25 10:00:00"))
        assertEquals("pkg/.Main", DeviceParsers.launchComponent("priority=0 preferredOrder=0 match=0\npkg/.Main\n"))
        assertFalse(DeviceParsers.launchSucceeded("Starting: Intent {}\nError: Activity class does not exist."))
    }
    private fun fixture(name: String) = javaClass.getResourceAsStream("/fixtures/$name")!!.bufferedReader().use { it.readText() }
}
