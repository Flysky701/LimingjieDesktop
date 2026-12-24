package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.capture.CaptureFrameBus
import com.landosol.toolbox.automation.capture.CapturedFrame
import com.landosol.toolbox.automation.session.ClientTerminationKind
import com.landosol.toolbox.automation.session.ClientTerminationResult
import com.landosol.toolbox.automation.session.FixedGameClientPresenceObserver
import com.landosol.toolbox.automation.session.GameClientRelaunchResult
import com.landosol.toolbox.automation.session.GameSessionResetBackend
import com.landosol.toolbox.automation.session.GameSessionResetStartResult
import com.landosol.toolbox.automation.session.GameSessionResetStatus
import com.landosol.toolbox.automation.session.GameSessionResetWorkflow
import com.landosol.toolbox.automation.session.SessionBlockKind
import com.landosol.toolbox.labyrinth.node.NodeMatchResult
import com.landosol.toolbox.labyrinth.node.NodePositionConflict
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.vision.NativeBitmap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthIncidentCaptureTest {
    private data class CapturedIncident(
        val reason: String,
        val bitmapRecycledAtCapture: Boolean,
        val width: Int,
        val height: Int,
        val stateMessage: String?,
    )

    @Test fun sessionCapturesIncidentSynchronouslyWithLiveBitmapOnFrameFailure() = runBlocking {
        val captured = CopyOnWriteArrayList<CapturedIncident>()
        val manager = AutomationSessionManager()
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            processorFactory = { { throw IllegalStateException("vision pipeline boom") } },
            incidentCapture = { reason, frame, state, _, _ ->
                captured += CapturedIncident(
                    reason = reason,
                    bitmapRecycledAtCapture = frame.bitmap.isRecycled,
                    width = frame.bitmap.width,
                    height = frame.bitmap.height,
                    stateMessage = state.message,
                )
            },
        )
        try {
            val started = session.start(dryRun = true)
            assertTrue(started is LabyrinthEntryRecognitionStartResult.Started)
            val bitmap = NativeBitmap.create(8, 6)
            CaptureFrameBus.dispatch(CapturedFrame(bitmap = bitmap, timestampMillis = 1_000L, frameSequence = 1L))
            withTimeout(5_000L) {
                session.state.first { it.status == LabyrinthEntryRecognitionStatus.STOPPED }
            }
            assertEquals(1, captured.size)
            val entry = captured.single()
            assertFalse(entry.bitmapRecycledAtCapture)
            assertEquals(8, entry.width)
            assertEquals(6, entry.height)
            assertTrue(entry.reason.contains("vision pipeline boom"))
            assertEquals(entry.reason, entry.stateMessage)
        } finally {
            session.stop("test cleanup")
        }
    }

    @Test fun sessionClearsStaleNodeBindingsWhenTransitioningOffMapPage() = runBlocking {
        val fixture = Batch2SessionFixture()
        try {
            fixture.start()
            val staleBindings = NodeMatchResult(
                currentNodeId = 100L,
                currentNodeType = 1,
                nextNode = null,
                visibleNodes = emptyList(),
                conflicts = listOf(NodePositionConflict(101L, 1, 2, 0, 0, 0.5)),
                isComplete = false,
            )
            fixture.state { it.copy(nodeBindings = staleBindings) }
            assertNotNull(fixture.session.state.value.nodeBindings)

            val eventResult = LabyrinthEntryFrameResult(
                observation = LabyrinthEntryPageObservation(
                    state = LabyrinthEntryPageState.EVENT_CHOICE,
                    confidence = 0.95,
                    stateScores = mapOf(LabyrinthEntryPageState.EVENT_CHOICE to 0.95),
                    anchorScores = LabyrinthAnchorScores(emptyMap()),
                ),
                matchedFeatures = emptyList(),
                elapsedMillis = 5L,
                frameWidth = 1920,
                frameHeight = 1080,
            )
            fixture.feed(eventResult, at = 1_000L)

            assertNull(fixture.session.state.value.nodeBindings)
        } finally {
            fixture.close()
        }
    }

    @Test fun resetWorkflowCapturesRetainedFrameOnTimeoutError() = runBlocking {
        val captured = CopyOnWriteArrayList<CapturedIncident>()
        val manager = AutomationSessionManager()
        val backend = object : GameSessionResetBackend {
            override val kind: ClientTerminationKind = ClientTerminationKind.FORCE_STOP
            override fun isSupported(): Boolean = true
            override suspend fun terminateClient(): ClientTerminationResult = ClientTerminationResult.TERMINATED
            override suspend fun relaunchClient(): GameClientRelaunchResult = GameClientRelaunchResult.LAUNCH_REQUESTED
        }
        val loadingResult = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
                confidence = 0.9,
                stateScores = mapOf(LabyrinthEntryPageState.GAME_LOADING_PROGRESS to 0.9),
                anchorScores = LabyrinthAnchorScores(emptyMap()),
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 3L,
            frameWidth = 6,
            frameHeight = 4,
        )
        val workflow = GameSessionResetWorkflow(
            sessionManager = manager,
            backend = backend,
            captureActive = { true },
            processorFactory = { { loadingResult } },
            blockClassifier = { SessionBlockKind.NONE },
            presence = FixedGameClientPresenceObserver(foreground = true),
            totalTimeoutMillis = 500L,
            incidentCapture = { reason, frame, state, _, _ ->
                assertTrue(frame.argbPixels == null)
                captured += CapturedIncident(
                    reason = reason,
                    bitmapRecycledAtCapture = frame.bitmap.isRecycled,
                    width = frame.bitmap.width,
                    height = frame.bitmap.height,
                    stateMessage = state.message,
                )
            },
        )
        try {
            val started = workflow.start(clientHardClosed = true)
            assertTrue(started is GameSessionResetStartResult.Started)
            delay(50L)
            CaptureFrameBus.dispatch(CapturedFrame(bitmap = NativeBitmap.create(6, 4), timestampMillis = 2_000L, frameSequence = 1L, argbPixels = IntArray(24)))
            val finalState = withTimeout(5_000L) {
                workflow.state.first { !it.running }
            }
            assertEquals(GameSessionResetStatus.ERROR, finalState.status)
            assertEquals(1, captured.size)
            val entry = captured.single()
            assertFalse(entry.bitmapRecycledAtCapture)
            assertEquals(6, entry.width)
            assertEquals(4, entry.height)
            assertTrue(entry.reason.contains("超时"))
        } finally {
            workflow.stop("test cleanup")
        }
    }
}
