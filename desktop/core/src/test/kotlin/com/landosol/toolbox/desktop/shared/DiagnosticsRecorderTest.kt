package com.landosol.toolbox.desktop.shared

import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.automation.overlay.AutomationOverlayPresentation
import com.landosol.toolbox.automation.session.GameSessionResetStage
import com.landosol.toolbox.automation.session.GameSessionResetState
import com.landosol.toolbox.automation.session.GameSessionResetStatus
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSessionState
import com.landosol.toolbox.labyrinth.LabyrinthFrameTiming
import com.landosol.toolbox.labyrinth.LabyrinthFrameTrace
import com.landosol.toolbox.labyrinth.debug.LabyrinthDiagnosticsRecorder
import com.landosol.toolbox.labyrinth.kernel.CustomPayload
import com.landosol.toolbox.labyrinth.kernel.KernelDomain
import com.landosol.toolbox.labyrinth.kernel.KernelEventEnvelope
import com.landosol.toolbox.labyrinth.kernel.KernelEventLog
import com.landosol.toolbox.labyrinth.node.NodeMatchResult
import com.landosol.toolbox.labyrinth.node.NodePositionConflict
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventOcrDiagnostics
import com.landosol.toolbox.labyrinth.vision.LabyrinthFastFrameObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopCategoryState
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemStatus
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopRefreshDialog
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopRefreshDialogKind
import com.landosol.toolbox.automation.capture.FrameQueueSnapshot
import com.landosol.toolbox.vision.NativeBitmap
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Test

class DiagnosticsRecorderTest {
    private val sessionId = AutomationSessionId(1L)
    private val presentation = AutomationOverlayPresentation(sessionId, "测试", "等待", dryRun = true)
    private val observation = LabyrinthEntryPageObservation(
        LabyrinthEntryPageState.UNKNOWN, 0.0, emptyMap(), LabyrinthAnchorScores(emptyMap()),
    )
    private val result = LabyrinthEntryFrameResult(observation, emptyList(), 1L)

    @Test fun refreshSummarySurvivesAnUnknownPageWithNoShelfOrRawDialogText() {
        LabyrinthDiagnosticsRecorder(processLogSource = { ByteArray(0) }).use { recorder ->
            val bitmap = NativeBitmap.create(8, 8)
            try {
                val state = LabyrinthEntryRecognitionSessionState(shopRefreshDiagnostics = mapOf(
                    "expectedFee" to "300", "gate" to "refresh_fee_mismatch", "confirmedAt" to "null"))
                val modal = result.copy(shopRefreshDialog = LabyrinthShopRefreshDialog(
                    LabyrinthShopRefreshDialogKind.REFRESH, 600, true, "PRIVATE_FIXTURE", capturedAtMillis = 123L))
                recorder.publish(bitmap, state, modal, presentation, nowMillis = 130L)
                val snapshot = export(recorder).json("latest-snapshot.json")
                val summary = snapshot.getValue("shopRefresh").jsonObject
                assertEquals("UNKNOWN", summary.getValue("page").jsonPrimitive.content)
                assertEquals("300", summary.getValue("expectedFee").jsonPrimitive.content)
                assertEquals(600L, summary.getValue("fee").jsonPrimitive.long)
                assertEquals(123L, summary.getValue("capturedAtMillis").jsonPrimitive.long)
                assertEquals("refresh_fee_mismatch", summary.getValue("gate").jsonPrimitive.content)
                assertFalse(snapshot.toString().contains("PRIVATE_FIXTURE"))
            } finally { bitmap.recycle() }
        }
    }

    @Test fun directExportRedactsLogsSnapshotsAndEventsAndRetainsCaptureTrace() {
        val captureTrace = "incident-trace-123"
        var traceId = captureTrace
        val events = KernelEventLog().apply {
            append(KernelEventEnvelope(
                eventSeq = 1L, traceId = captureTrace, causeEventSeq = null, timestampMillis = 123L,
                frameSeq = null, sceneEpoch = 0L, domain = KernelDomain.CUSTOM_HOOK, kind = "fixture",
                reasonCode = "fixture", summary = "password=event-fixture",
                payload = CustomPayload(mapOf("secret" to "payload-fixture")),
            ))
        }
        LabyrinthDiagnosticsRecorder(
            processLogSource = { "Authorization: Bearer process-fixture\n".encodeToByteArray() },
            userLogSource = { "用户消息 session_key=console-fixture\n".encodeToByteArray() },
            traceIdProvider = { traceId },
        ).use { recorder ->
            val bitmap = NativeBitmap.create(8, 8)
            try {
                val state = LabyrinthEntryRecognitionSessionState(message = "token=state-fixture")
                recorder.attachKernelEventSource(events)
                recorder.publish(bitmap, state, result, presentation, nowMillis = 123L)
                recorder.captureIncident("test incident", bitmap, state, result, presentation, nowMillis = 123L)
                traceId = "export-trace-456"
                val entries = export(recorder)
                assertEquals("traceId=$traceId\n", entries.getValue("summary.txt").decodeToString())
                assertEquals(traceId, entries.json("manifest.json").getValue("traceId").jsonPrimitive.content)
                assertEquals("Authorization: <redacted>\n", entries.getValue("process.log").decodeToString())
                assertEquals("用户消息 session_key=<redacted>\n", entries.getValue("user-console.log").decodeToString())
                for (name in listOf("latest-snapshot.json", "state-history.jsonl", "incidents/001_test_incident.json")) {
                    val snapshot = entries.json(name)
                    assertEquals(captureTrace, snapshot.getValue("traceId").jsonPrimitive.content)
                    assertEquals("token=<redacted>", snapshot.getValue("message").jsonPrimitive.content)
                }
                val event = entries.json("kernel/events.ndjson")
                assertEquals(captureTrace, event.getValue("traceId").jsonPrimitive.content)
                assertEquals("password=<redacted>", event.getValue("summary").jsonPrimitive.content)
                assertFalse(event.toString().contains("payload-fixture"))
                assertTrue(event.toString().contains("<redacted>"))
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test fun directExportDefaultsToAppLoggerAndOmitsEmptyConsoleAndDetachedKernel() {
        AppLogger.i("DiagnosticsFixture", "shared snapshot token=snapshot-fixture")
        LabyrinthDiagnosticsRecorder(userLogSource = { ByteArray(0) }).use { recorder ->
            val entries = export(recorder)
            val text = entries.getValue("process.log").decodeToString()
            assertTrue(text.contains("DiagnosticsFixture: shared snapshot token=<redacted>"))
            assertFalse(text.contains("snapshot-fixture"))
            assertFalse(entries.containsKey("user-console.log"))
            assertFalse(entries.containsKey("kernel/events.ndjson"))
            assertEquals("waiting", entries.json("latest-snapshot.json").getValue("status").jsonPrimitive.content)
        }
    }

    @Test fun incidentRingRetainsTenLosslessPngs() {
        LabyrinthDiagnosticsRecorder(processLogSource = { ByteArray(0) }).use { recorder ->
            val pixels = intArrayOf(0xff123456.toInt(), 0x80234567.toInt(), 0xffa0b0c0.toInt(), 0xff0369ab.toInt())
            val bitmap = NativeBitmap.create(pixels, 2, 2)
            try {
                for (i in 1..11) {
                    recorder.captureIncident("test incident", bitmap, LabyrinthEntryRecognitionSessionState(),
                        result, presentation, nowMillis = i.toLong())
                }
                assertEquals(10, recorder.incidentCount())
                val entries = export(recorder)
                val prefixes = (2..11).map { "incidents/%03d_test_incident".format(it) }
                assertEquals(prefixes.flatMap { listOf("$it.png", "$it.json") }.toSet(),
                    entries.keys.filter { it.startsWith("incidents/") }.toSet())
                val png = ImageIO.read(entries.getValue("${prefixes.first()}.png").inputStream())
                assertEquals(2, png.width)
                assertEquals(2, png.height)
                assertArrayEquals(pixels, png.getRGB(0, 0, 2, 2, null, 0, 2))
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test fun detailedAndFastHistoriesAreBoundedAndRetainTheirOwnTimestamps() {
        LabyrinthDiagnosticsRecorder(processLogSource = { ByteArray(0) }).use { recorder ->
            val bitmap = NativeBitmap.create(2, 2)
            try {
                val state = LabyrinthEntryRecognitionSessionState(sessionId = sessionId)
                for (frame in 1L..601L) {
                    recorder.publish(bitmap, state.copy(frameCount = frame), result, presentation, nowMillis = frame)
                    recorder.publishFastFrame(LabyrinthFastFrameObservation(observation, frame, frame + 1000, 2, 2, 0), state)
                }
                recorder.publishReset(
                    bitmap, GameSessionResetState(status = GameSessionResetStatus.RUNNING, sessionId = sessionId),
                    result, presentation, nowMillis = 602L,
                )
                val entries = export(recorder)
                val detailed = entries.getValue("state-history.jsonl").decodeToString().trimEnd().lines()
                val fast = entries.getValue("fast/history.ndjson").decodeToString().trimEnd().lines()
                assertEquals(600, detailed.size)
                assertEquals(600, fast.size)
                assertEquals(3L, Json.parseToJsonElement(detailed.first()).jsonObject.getValue("timestamp").jsonPrimitive.long)
                assertEquals(1002L, Json.parseToJsonElement(fast.first()).jsonObject.getValue("timestamp").jsonPrimitive.long)
                val latest = entries.json("latest-snapshot.json")
                assertEquals(602L, latest.getValue("timestamp").jsonPrimitive.long)
                assertEquals(GameSessionResetStage.PENDING.name, latest.getValue("reset").jsonObject.getValue("stage").jsonPrimitive.content)
                assertEquals(1601L, latest.getValue("fastObservation").jsonObject.getValue("timestamp").jsonPrimitive.long)
                assertEquals(0, recorder.incidentCount())
                assertFalse(entries.keys.any { it.endsWith(".jpg") })
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test fun autoIncidentsMatchRuntimeStallsAndNormalizeDynamicCooldownKeys() {
        LabyrinthDiagnosticsRecorder(processLogSource = { ByteArray(0) }).use { recorder ->
            val bitmap = NativeBitmap.create(4, 4)
            try {
                // L1: real stall/timeout messages trigger auto incident capture.
                val eventObs = LabyrinthEntryPageObservation(
                    LabyrinthEntryPageState.EVENT_CHOICE, 0.9, emptyMap(), LabyrinthAnchorScores(emptyMap()),
                )
                val eventResult = LabyrinthEntryFrameResult(eventObs, emptyList(), 10L)
                recorder.publish(
                    bitmap,
                    LabyrinthEntryRecognitionSessionState(frameCount = 1, message = "事件页连续120秒无进展，已停止"),
                    eventResult,
                    presentation,
                    nowMillis = 1_000L,
                )
                assertEquals(1, recorder.incidentCount())

                // L3: changing numeric milliseconds in actionRejectReason still respect 5s cooldown.
                val conflict = NodePositionConflict(101L, 1, 2, 0, 0, 0.5)
                val conflictBindings = NodeMatchResult(
                    currentNodeId = 100L, currentNodeType = 1, nextNode = null,
                    visibleNodes = emptyList(), conflicts = listOf(conflict), isComplete = false,
                )
                recorder.publish(
                    bitmap,
                    LabyrinthEntryRecognitionSessionState(
                        frameCount = 2,
                        nodeBindings = conflictBindings,
                        frameTrace = LabyrinthFrameTrace(actionRejectReason = "node-cooldown:4780ms"),
                    ),
                    result,
                    presentation,
                    nowMillis = 2_000L,
                )
                recorder.publish(
                    bitmap,
                    LabyrinthEntryRecognitionSessionState(
                        frameCount = 3,
                        nodeBindings = conflictBindings,
                        frameTrace = LabyrinthFrameTrace(actionRejectReason = "node-cooldown:4512ms"),
                    ),
                    result,
                    presentation,
                    nowMillis = 2_500L,
                )
                assertEquals(2, recorder.incidentCount())

                // L3: fluctuating exhausted shop item count still respects 5s cooldown.
                fun shopResult(exhaustedCount: Int) = LabyrinthEntryFrameResult(
                    observation = LabyrinthEntryPageObservation(
                        LabyrinthEntryPageState.SHOP, 0.9, emptyMap(), LabyrinthAnchorScores(emptyMap()),
                    ),
                    matchedFeatures = emptyList(),
                    elapsedMillis = 5L,
                    shopObservation = LabyrinthShopObservation(
                        items = (1..exhaustedCount).map { idx ->
                            LabyrinthShopItemMatch(
                                slotId = "slot-$idx",
                                screenRect = EntryPixelRect(0, 0, 10, 10),
                                buyButtonRect = EntryPixelRect(0, 0, 5, 5),
                                buyButtonScore = 0.8,
                                status = LabyrinthShopItemStatus.AVAILABLE,
                                categoryState = LabyrinthShopCategoryState.EXHAUSTED,
                            )
                        },
                    ),
                )
                recorder.publish(bitmap, LabyrinthEntryRecognitionSessionState(frameCount = 4), shopResult(1), presentation, nowMillis = 8_000L)
                recorder.publish(bitmap, LabyrinthEntryRecognitionSessionState(frameCount = 5), shopResult(2), presentation, nowMillis = 9_000L)
                assertEquals(3, recorder.incidentCount())

                // L1: explicit reset incident captures PNG + reset metadata and suppresses same-frame auto duplicate.
                val resetState = GameSessionResetState(
                    status = GameSessionResetStatus.ERROR,
                    sessionId = sessionId,
                    stage = GameSessionResetStage.FAILED,
                    frameCount = 9,
                    message = "会话重置超时",
                )
                recorder.captureResetIncident("会话重置超时", bitmap, resetState, result, presentation, nowMillis = 20_000L)
                recorder.publishReset(bitmap, resetState, result, presentation, nowMillis = 20_000L)
                assertEquals(4, recorder.incidentCount())
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test fun serializesEventOcrTitleFingerprintReuseRejectReasonAndFastTimingFields() {
        LabyrinthDiagnosticsRecorder(processLogSource = { ByteArray(0) }).use { recorder ->
            val bitmap = NativeBitmap.create(4, 4)
            try {
                val frameResult = LabyrinthEntryFrameResult(
                    observation = LabyrinthEntryPageObservation(
                        LabyrinthEntryPageState.EVENT_CHOICE, 0.95, emptyMap(), LabyrinthAnchorScores(emptyMap()),
                    ),
                    matchedFeatures = emptyList(),
                    elapsedMillis = 12L,
                    eventOcrDiagnostics = LabyrinthEventOcrDiagnostics(
                        status = "WAITING_OCR",
                        fingerprint = "fp-full",
                        titleFingerprint = "fp-title-abcd",
                        reuseRejectReason = "title_drift_3bits",
                    ),
                )
                val timing = LabyrinthFrameTiming(
                    frameSequence = 42L,
                    captureConvertMillis = 3L,
                    captureToWorkerMillis = 4L,
                    queueWaitMillis = 2L,
                    visionMillis = 12L,
                    sessionHandlingMillis = 1L,
                    responseIntervalMillis = 300L,
                    queue = FrameQueueSnapshot(1, 1, 0, 0, 0),
                    nodeScanHoldReason = null,
                    fastVisionMillis = 7L,
                    fastReusedInDetail = true,
                )
                recorder.publish(
                    bitmap,
                    LabyrinthEntryRecognitionSessionState(sessionId = sessionId, frameTiming = timing),
                    frameResult,
                    presentation,
                    nowMillis = 500L,
                )
                val latest = export(recorder).json("latest-snapshot.json")
                val eventOcr = latest.getValue("eventOcr").jsonObject
                assertEquals("fp-title-abcd", eventOcr.getValue("titleFingerprint").jsonPrimitive.content)
                assertEquals("title_drift_3bits", eventOcr.getValue("reuseRejectReason").jsonPrimitive.content)
                val frameTiming = latest.getValue("frameTiming").jsonObject
                assertEquals(7L, frameTiming.getValue("fastVisionMillis").jsonPrimitive.long)
                assertTrue(frameTiming.getValue("fastReusedInDetail").jsonPrimitive.boolean)
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun Map<String, ByteArray>.json(name: String): JsonObject = Json.parseToJsonElement(getValue(name).decodeToString()).jsonObject

    private fun export(recorder: LabyrinthDiagnosticsRecorder): Map<String, ByteArray> =
        ZipInputStream(recorder.exportDiagnosticZip().inputStream()).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }
}
