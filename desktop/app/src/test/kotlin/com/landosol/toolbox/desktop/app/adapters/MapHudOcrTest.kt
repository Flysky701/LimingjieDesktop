package com.landosol.toolbox.desktop.app.adapters

import com.landosol.toolbox.desktop.ocr.OnnxOcrEngine
import com.landosol.toolbox.desktop.shared.CaptchaHost
import com.landosol.toolbox.desktop.shared.CaptchaSession
import com.landosol.toolbox.desktop.shared.DesktopBindings
import com.landosol.toolbox.desktop.shared.DesktopServices
import com.landosol.toolbox.desktop.shared.DeviceIdentitySnapshot
import com.landosol.toolbox.desktop.shared.DeviceIdentityStore
import com.landosol.toolbox.desktop.shared.OcrPort
import com.landosol.toolbox.desktop.shared.SecretProtector
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthMapHudObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthMapHudResolver
import com.landosol.toolbox.protocol.bilibili.CaptchaChallenge
import com.landosol.toolbox.vision.NativeBitmap
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class MapHudOcrTest {
    private data class ExpectedHud(
        val fileName: String,
        val units: Int,
        val relics: Int,
        val coins: Int,
    )

    @Test
    fun `reads confirmed map HUD unit count relic count and alpha coins across tracked screenshots`() = runBlocking {
        val fixtures = listOf(
            ExpectedHud("node-target-missed-20260916.jpg", units = 11, relics = 1, coins = 3640),
            ExpectedHud("node-link-20260914.png", units = 16, relics = 4, coins = 5450),
            ExpectedHud("final-boss-active-20260909.jpg", units = 24, relics = 10, coins = 40),
        )
        val engine = OnnxOcrEngine()
        val services = DesktopServices(
            OcrPort(engine::submit),
            object : SecretProtector {
                override fun protect(plaintext: ByteArray, entropy: ByteArray) = error("unused")
                override fun unprotect(blob: ByteArray, entropy: ByteArray) = error("unused")
            },
            object : DeviceIdentityStore {
                override fun current(): DeviceIdentitySnapshot? = null
                override fun save(snapshot: DeviceIdentitySnapshot) = error("unused")
            },
            object : CaptchaHost {
                override fun open(
                    challenge: CaptchaChallenge,
                    onSolved: (String) -> Unit,
                    onError: (String) -> Unit,
                ): CaptchaSession = error("unused")
                override fun browse(url: String) = false
                override fun close() = Unit
            },
            { byteArrayOf() },
        )
        DesktopBindings.install(services)
        try {
            for (expected in fixtures) {
                val file = File("../core/src/test/resources/labyrinth/${expected.fileName}")
                assertTrue("Missing fixture ${file.absolutePath}", file.isFile)
                val image = ImageIO.read(file)
                val bitmap = NativeBitmap.create(
                    image.getRGB(0, 0, image.width, image.height, null, 0, image.width),
                    image.width,
                    image.height,
                )
                val resolver = LabyrinthMapHudResolver()
                val baseFrame = LabyrinthEntryFrameResult(
                    observation = LabyrinthEntryPageObservation(
                        LabyrinthEntryPageState.NODE_SELECTION,
                        0.95,
                        mapOf(LabyrinthEntryPageState.NODE_SELECTION to 0.95),
                        LabyrinthAnchorScores(emptyMap()),
                    ),
                    matchedFeatures = emptyList(),
                    elapsedMillis = 1L,
                )
                try {
                    var ts = 1_000L
                    var last: LabyrinthMapHudObservation? = null
                    val confirmed = try {
                        withTimeout(20_000L) {
                            while (true) {
                                ts += 100L
                                last = resolver.resolve(bitmap, baseFrame, ts).mapHudObservation
                                if (last?.unitCountConfirmed == true &&
                                    last?.relicCountConfirmed == true &&
                                    last?.coinBalanceConfirmed == true
                                ) {
                                    break
                                }
                                delay(30L)
                            }
                            requireNotNull(last)
                        }
                    } catch (e: Throwable) {
                        throw AssertionError("Timed out reading HUD for ${expected.fileName}; last=$last", e)
                    }
                    assertEquals("${expected.fileName} units", expected.units, confirmed.unitCount)
                    assertEquals("${expected.fileName} relics", expected.relics, confirmed.relicCount)
                    assertEquals("${expected.fileName} coins", expected.coins, confirmed.coinBalance)
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            DesktopBindings.release(services)
            engine.close()
        }
    }
}
