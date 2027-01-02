package com.landosol.toolbox.labyrinth.debug

import com.landosol.toolbox.AppVersion
import com.landosol.toolbox.automation.capture.CaptureTelemetry
import com.landosol.toolbox.automation.overlay.AutomationOverlayPresentation
import com.landosol.toolbox.automation.session.GameSessionResetState
import com.landosol.toolbox.automation.session.GameSessionResetStatus
import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.core.logging.LogRedactor
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSessionState
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionStatus
import com.landosol.toolbox.labyrinth.LabyrinthEventChoiceDecision
import com.landosol.toolbox.labyrinth.LabyrinthRoutePreviewCache
import com.landosol.toolbox.labyrinth.kernel.KernelEvent
import com.landosol.toolbox.labyrinth.kernel.KernelEventLog
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthFastFrameObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopCategoryState
import com.landosol.toolbox.vision.NativeBitmap
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Records bounded maze diagnostics in memory and exports a redacted ZIP on demand. */
class LabyrinthDiagnosticsRecorder(
    private val runtimeDiagnostics: LabyrinthRuntimeDiagnostics? = null,
    private val processLogSource: () -> ByteArray = AppLogger::snapshot,
    private val userLogSource: (() -> ByteArray?)? = null,
    private val traceIdProvider: () -> String? = AppLogger::currentTraceId,
) : Closeable {
    private data class IncidentEntry(val sequence: Long, val slug: String, val png: ByteArray, val json: ByteArray) {
        val totalBytes: Long get() = png.size.toLong() + json.size
    }

    private data class ExportSnapshot(
        val states: List<String>,
        val fastStates: List<String>,
        val incidents: List<IncidentEntry>,
        val kernelSource: KernelEventLog?,
    )

    private val lock = Any()
    private var closed = false
    private var kernelSource: KernelEventLog? = null
    @Volatile private var ocrHealthSource: (() -> Map<String, Any?>)? = null
    private val recentStates = ArrayDeque<String>()
    private val recentFastStates = ArrayDeque<String>()
    private val recentIncidents = ArrayDeque<IncidentEntry>()
    private var incidentSequence = 0L
    private var incidentTotalBytes = 0L
    private var lastAutoIncidentKey: String? = null
    private var lastAutoIncidentAt = Long.MIN_VALUE
    private var lastExplicitIncidentAt = Long.MIN_VALUE
    private var lastExplicitIncidentFrameCount = Long.MIN_VALUE

    fun attachKernelEventSource(source: KernelEventLog?) = synchronized(lock) {
        if (!closed) kernelSource = source
    }

    fun attachOcrHealthSource(source: (() -> Map<String, Any?>)?) = synchronized(lock) {
        if (!closed) ocrHealthSource = source
    }

    fun incidentCount(): Int = synchronized(lock) { recentIncidents.size }

    fun publishFastFrame(
        observation: LabyrinthFastFrameObservation,
        state: LabyrinthEntryRecognitionSessionState,
    ) {
        val payload = labyrinthFastDiagnosticPayload(
            observation, state, System.currentTimeMillis(), AppVersion.name, AppVersion.code,
        ).toDiagnosticJson()
        val json = JsonObject(payload + ("traceId" to JsonPrimitive(currentTraceId()))).toString()
        synchronized(lock) {
            if (closed) return
            recentFastStates.addLast(json)
            if (recentFastStates.size > STATE_HISTORY_LIMIT) recentFastStates.removeFirst()
        }
    }

    fun publish(
        bitmap: NativeBitmap,
        state: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult,
        presentation: AutomationOverlayPresentation,
        nowMillis: Long = System.currentTimeMillis(),
    ) = publishFrame(bitmap, state, result, presentation, nowMillis)

    fun publishReset(
        bitmap: NativeBitmap,
        state: GameSessionResetState,
        result: LabyrinthEntryFrameResult,
        presentation: AutomationOverlayPresentation,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val (session, reset) = resetSessionSnapshot(state)
        publishFrame(bitmap, session, result, presentation, nowMillis, reset)
    }

    fun captureResetIncident(
        reason: String,
        bitmap: NativeBitmap,
        state: GameSessionResetState,
        result: LabyrinthEntryFrameResult,
        presentation: AutomationOverlayPresentation,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val (session, reset) = resetSessionSnapshot(state)
        captureIncidentInternal(reason, bitmap, session, result, presentation, nowMillis, reset)
    }

    private fun resetSessionSnapshot(state: GameSessionResetState): Pair<LabyrinthEntryRecognitionSessionState, JsonObject> {
        val status = when (state.status) {
            GameSessionResetStatus.IDLE -> LabyrinthEntryRecognitionStatus.IDLE
            GameSessionResetStatus.RUNNING -> LabyrinthEntryRecognitionStatus.RUNNING
            GameSessionResetStatus.STOPPED -> LabyrinthEntryRecognitionStatus.STOPPED
            GameSessionResetStatus.ERROR -> LabyrinthEntryRecognitionStatus.ERROR
        }
        val session = LabyrinthEntryRecognitionSessionState(
            status = status,
            sessionId = state.sessionId,
            dryRun = false,
            paused = state.paused,
            frameCount = state.frameCount,
            actionCount = state.actionCount,
            message = "会话重置 ${state.stage.name}：${state.message.orEmpty()}",
        )
        val reset = buildJsonObject {
            put("stage", state.stage.name)
            put("lastBlock", state.lastBlock.name)
        }
        return session to reset
    }

    private fun publishFrame(
        bitmap: NativeBitmap,
        state: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult,
        presentation: AutomationOverlayPresentation,
        nowMillis: Long,
        reset: JsonObject? = null,
    ) {
        val json = buildJson(state, result, presentation, nowMillis, reset)
        detectAutoIncidentReason(state, result)?.let { (reasonKey, reasonLabel) ->
            val shouldCapture = synchronized(lock) {
                if (closed) return
                val alreadyExplicit = lastExplicitIncidentAt == nowMillis &&
                    lastExplicitIncidentFrameCount == state.frameCount
                if (alreadyExplicit) {
                    false
                } else if (lastAutoIncidentKey == reasonKey && nowMillis - lastAutoIncidentAt < INCIDENT_COOLDOWN_MILLIS) {
                    false
                } else {
                    lastAutoIncidentKey = reasonKey
                    lastAutoIncidentAt = nowMillis
                    true
                }
            }
            if (shouldCapture) storeIncident(reasonLabel, bitmap, json, nowMillis)
        }
        synchronized(lock) {
            if (closed) return
            recentStates.addLast(JsonObject(json + ("incidentCount" to JsonPrimitive(recentIncidents.size))).toString())
            if (recentStates.size > STATE_HISTORY_LIMIT) recentStates.removeFirst()
        }
    }

    fun captureIncident(
        reason: String,
        bitmap: NativeBitmap,
        state: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult,
        presentation: AutomationOverlayPresentation,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        captureIncidentInternal(reason, bitmap, state, result, presentation, nowMillis, reset = null)
    }

    private fun captureIncidentInternal(
        reason: String,
        bitmap: NativeBitmap,
        state: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult,
        presentation: AutomationOverlayPresentation,
        nowMillis: Long,
        reset: JsonObject?,
    ) {
        synchronized(lock) {
            if (closed) return
            lastExplicitIncidentAt = nowMillis
            lastExplicitIncidentFrameCount = state.frameCount
        }
        storeIncident(reason, bitmap, buildJson(state, result, presentation, nowMillis, reset), nowMillis)
    }

    private fun storeIncident(reason: String, bitmap: NativeBitmap, snapshot: JsonObject, nowMillis: Long) {
        try {
            val safeReason = LogRedactor.redact(reason)
            val png = ByteArrayOutputStream().use { output ->
                check(bitmap.compress(NativeBitmap.CompressFormat.PNG, 100, output)) { "PNG encoder unavailable" }
                output.toByteArray()
            }
            val meta = buildJsonObject {
                snapshot.forEach { (key, value) -> put(key, value) }
                put("incidentReason", safeReason)
                put("incidentCapturedAtMillis", nowMillis)
            }
            val json = LogRedactor.redactJson(meta).toString().encodeToByteArray()
            if (png.size.toLong() + json.size > MAX_INCIDENT_BYTES) return
            val slug = safeReason.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9_-]+"), "_")
                .trim('_')
                .ifEmpty { "incident" }
                .take(40)
            synchronized(lock) {
                if (closed) return
                val entry = IncidentEntry(++incidentSequence, slug, png, json)
                recentIncidents.addLast(entry)
                incidentTotalBytes += entry.totalBytes
                while (recentIncidents.size > MAX_INCIDENT_COUNT || incidentTotalBytes > MAX_INCIDENT_BYTES) {
                    incidentTotalBytes -= recentIncidents.removeFirst().totalBytes
                }
            }
        } catch (failure: Exception) {
            AppLogger.w(LOG_TAG, "lossless incident capture failed", failure)
        }
    }

    private fun detectAutoIncidentReason(
        state: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult,
    ): Pair<String, String>? {
        val page = result.observation.state.name
        val reject = state.frameTrace.actionRejectReason
        val message = state.message.orEmpty()
        return when {
            state.status == LabyrinthEntryRecognitionStatus.ERROR ->
                "error:$page:${normalizeReasonKeySegment(message)}" to "session_error"
            state.nodeBindings?.conflicts?.isNotEmpty() == true || reject?.contains("conflict") == true ->
                "conflict:${state.nodeBindings?.nextNode?.blockId}:${normalizeReasonKeySegment(reject)}" to "node_conflict"
            isStallOrTimeoutIncident(reject, message) ->
                "timeout:$page:${normalizeReasonKeySegment(reject ?: message)}" to "action_timeout"
            result.battleFailure != null ->
                "battle_failed:${result.battleFailure.layout.name}" to "battle_failed"
            else -> {
                val exhausted = result.shopObservation?.items.orEmpty().count {
                    it.categoryState == LabyrinthShopCategoryState.EXHAUSTED
                }
                if (exhausted > 0) "shop_exhausted" to "shop_ocr_exhausted" else null
            }
        }
    }

    private fun isStallOrTimeoutIncident(reject: String?, message: String): Boolean {
        if (reject?.contains("timeout", ignoreCase = true) == true) return true
        if (message.isBlank()) return false
        return message.contains("超时") ||
            message.contains("超过限定时间") ||
            message.contains("未在限定时间内") ||
            message.contains("没有确认成员变化") ||
            STALL_NO_PROGRESS_PATTERN.containsMatchIn(message) ||
            ACTION_NO_RETURN_PATTERN.containsMatchIn(message) ||
            DIALOG_NOT_CLOSED_PATTERN.containsMatchIn(message)
    }

    private fun normalizeReasonKeySegment(raw: String?): String =
        raw.orEmpty().trim().replace(DYNAMIC_NUMBER_PATTERN, "#").take(64)

    fun exportDiagnosticZip(): ByteArray {
        val snapshot = synchronized(lock) {
            ExportSnapshot(recentStates.toList(), recentFastStates.toList(), recentIncidents.toList(), kernelSource)
        }
        val traceId = currentTraceId()
        val manifest = buildJsonObject { put("traceId", traceId) }
        val latest = buildJsonObject {
            val detailed = snapshot.states.lastOrNull()
            if (detailed != null) {
                Json.parseToJsonElement(detailed).jsonObject.forEach { (key, value) -> put(key, value) }
            } else {
                put("status", "waiting")
                put("traceId", traceId)
            }
            put("fastObservation", snapshot.fastStates.lastOrNull()?.let(Json::parseToJsonElement)
                ?: buildJsonObject { put("available", false) })
        }

        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun entry(name: String, content: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
            fun textEntry(name: String, content: String) = entry(name, content.encodeToByteArray())
            fun historyEntry(name: String, lines: Sequence<String>) {
                zip.putNextEntry(ZipEntry(name))
                for (line in lines) {
                    zip.write(redactedJson(line).encodeToByteArray())
                    zip.write('\n'.code)
                }
                zip.closeEntry()
            }

            textEntry("manifest.json", manifest.toString())
            textEntry("summary.txt", "traceId=${traceId.orEmpty()}\n")
            textEntry("latest-snapshot.json", LogRedactor.redactJson(latest).toString())
            historyEntry("state-history.jsonl", snapshot.states.asSequence())
            historyEntry("fast/history.ndjson", snapshot.fastStates.asSequence())
            runtimeDiagnostics?.let { diagnostics ->
                textEntry("environment.json", redactedJson(diagnostics.environmentJson().decodeToString()))
                historyEntry("runtime/history.ndjson", diagnostics.historyNdjson().decodeToString()
                    .lineSequence().filter(String::isNotBlank))
            }
            textEntry("process.log", LogRedactor.redact(processLogSource().decodeToString()))
            userLogSource?.invoke()?.takeIf { it.isNotEmpty() }?.let {
                textEntry("user-console.log", LogRedactor.redact(it.decodeToString()))
            }
            snapshot.kernelSource?.let { source ->
                val events = source.recent().joinToString("\n") {
                    LogRedactor.redactJson(Json.encodeToJsonElement<KernelEvent>(it)).toString()
                }
                textEntry("kernel/events.ndjson", events)
            }
            snapshot.incidents.forEach { incident ->
                val prefix = "incidents/%03d_%s".format(Locale.US, incident.sequence, incident.slug)
                entry("$prefix.png", incident.png)
                entry("$prefix.json", incident.json)
            }
        }
        return bytes.toByteArray()
    }

    private fun currentTraceId(): String? = traceIdProvider()?.let(LogRedactor::redact)

    private fun redactedJson(json: String): String = LogRedactor.redactJson(Json.parseToJsonElement(json)).toString()

    override fun close() = synchronized(lock) {
        closed = true
        kernelSource = null
        ocrHealthSource = null
        recentStates.clear()
        recentFastStates.clear()
        recentIncidents.clear()
        incidentTotalBytes = 0L
        lastAutoIncidentKey = null
    }

    private fun buildJson(
        state: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult,
        presentation: AutomationOverlayPresentation,
        nowMillis: Long,
        reset: JsonObject? = null,
    ): JsonObject = buildJsonObject {
        reset?.let { put("reset", it) }
        put("appVersion", AppVersion.name)
        put("appVersionCode", AppVersion.code)
        put("timestamp", nowMillis)
        put("elapsedRealtimeMillis", MonotonicClock.elapsedRealtime())
        put("traceId", currentTraceId())
        put("historyLimit", STATE_HISTORY_LIMIT)
        put("sessionId", state.sessionId?.value)
        put("sessionStatus", state.status.name)
        val capture = CaptureTelemetry.snapshot()
        put("captureCounters", buildJsonObject {
            put("scope", "process_lifetime")
            put("callbacks", capture.callbacks)
            put("acquiredImages", capture.acquiredImages)
            put("convertedFrames", capture.convertedFrames)
            put("captureIntervalDropped", capture.intervalDropped)
            put("orientationDropped", capture.orientationDropped)
            put("noConsumerDropped", capture.noConsumerDropped)
            put("conversionErrors", capture.conversionErrors)
        })
        val roiOcr = com.landosol.toolbox.labyrinth.vision.RelicRoiOcrTelemetry.snapshot()
        put("relicRoiOcr", buildJsonObject {
            put("scope", "process_lifetime")
            put("durationScope", "roi_prepare_to_engine_callback_not_business_ack")
            put("requests", roiOcr.requests)
            put("completions", roiOcr.completions)
            put("inFlight", roiOcr.inFlight)
            put("last", roiOcr.last?.let { last -> buildJsonObject {
                put("id", last.id)
                put("slot", last.slot)
                put("capturedAtMillis", last.capturedAtMillis)
                put("durationMillis", last.durationMillis)
                put("textLength", last.textLength)
            } } ?: JsonNull)
        })
        put("balancedDiagnostics", state.balancedDiagnostics?.let { labyrinthBalancedDiagnosticPayload(it).toDiagnosticJson() } ?: JsonNull)
        put("frameTiming", state.frameTiming?.let { timing -> buildJsonObject {
            put("frameSequence", timing.frameSequence)
            put("captureConvertMillis", timing.captureConvertMillis)
            put("captureToWorkerMillis", timing.captureToWorkerMillis)
            put("queueWaitMillis", timing.queueWaitMillis)
            put("visionMillis", timing.visionMillis)
            put("sessionHandlingMillis", timing.sessionHandlingMillis)
            put("responseIntervalMillis", timing.responseIntervalMillis)
            put("queueSeen", timing.queue.seen)
            put("queueAccepted", timing.queue.accepted)
            put("queueIntervalDropped", timing.queue.intervalDropped)
            put("queueInvalidDropped", timing.queue.invalidDropped)
            put("queueReplaced", timing.queue.replaced)
            put("nodeScanHoldReason", timing.nodeScanHoldReason)
            put("nodeScanQueryTimestampMillis", timing.nodeScanQueryTimestampMillis)
            put("nodeScanTimeBasis", if (timing.nodeScanQueryTimestampMillis != null) "captured_frame_timestamp" else null)
            put("discardedRoleDecisionResults", timing.discardedRoleDecisionResults)
            put("fastVisionMillis", timing.fastVisionMillis)
            put("fastReusedInDetail", timing.fastReusedInDetail)
            put("roleRound", timing.roleRound?.let { r -> buildJsonObject {
                put("generation", r.generation); put("phase", r.phase)
                put("selectedId", r.selectedId); put("token", r.token)
                put("dispatchedAtMillis", r.dispatchedAtMillis)
                put("feedbackAfterMillis", r.feedbackAfterMillis)
                put("newRoundEvidenceFrames", r.newRoundEvidenceFrames)
            } } ?: JsonNull)
            put("bossTabAction", timing.bossTabAction?.let { r -> buildJsonObject {
                put("sourceIndex", r.sourceIndex); put("expectedIndex", r.expectedIndex)
                put("phase", r.phase); put("active", r.active)
                put("dispatchedAtMillis", r.dispatchedAtMillis)
                put("feedbackAfterMillis", r.feedbackAfterMillis)
                put("ackFrames", r.ackFrames); put("lastEvidenceAtMillis", r.lastEvidenceAtMillis)
            } } ?: JsonNull)
        } } ?: JsonNull)
        // 路线预览的缓存键：包含当前节点，推进到下一格才会让页面重新取一次。
        put("routePreviewKey", LabyrinthRoutePreviewCache.key())
        put("title", presentation.title)
        put("status", presentation.status)
        put("detail", presentation.detail.orEmpty())
        put("dryRun", presentation.dryRun)
        put("paused", presentation.paused)
        put("page", result.observation.state.name)
        put("pageConfidence", result.observation.confidence)
        put("pageReason", result.observation.reason)
        fun rectJson(rect: EntryPixelRect?): JsonElement = rect?.let {
            buildJsonObject {
                put("left", it.left)
                put("top", it.top)
                put("width", it.width)
                put("height", it.height)
            }
        } ?: JsonNull
        put("eventOcr", result.eventOcrDiagnostics?.let { diagnostic ->
            buildJsonObject {
                put("status", diagnostic.status)
                put("crop", rectJson(diagnostic.cropRect))
                put("fingerprint", diagnostic.fingerprint)
                put("titleFingerprint", diagnostic.titleFingerprint)
                put("reuseRejectReason", diagnostic.reuseRejectReason)
                put("completeLayoutCount", diagnostic.completeLayoutCount)
                put("buttonConfidencesByOptionCount", buildJsonObject {
                    diagnostic.buttonConfidencesByOptionCount.forEach { (count, scores) ->
                        put(count.toString(), JsonArray(scores.map(::JsonPrimitive)))
                    }
                })
                put("requestScheduled", diagnostic.requestScheduled)
                put("rawText", diagnostic.rawText)
                put("candidateEventId", diagnostic.candidateEventId)
                put("candidateScore", diagnostic.candidateScore)
                put("rivalMargin", diagnostic.rivalMargin)
                put("stableFrames", diagnostic.stableFrames)
                put("trusted", diagnostic.trusted)
                put("cache", diagnostic.cache?.let { cache -> buildJsonObject {
                    put("status", cache.status)
                    put("ageMillis", cache.ageMillis)
                    put("lifetimeMillis", cache.cacheLifetimeMillis)
                    put("fingerprintDistance", cache.fingerprintDistance)
                    put("cachedCrop", rectJson(cache.cachedCropRect))
                    put("cachedRequestId", cache.cachedRequestId)
                    put("pendingRequestId", cache.pendingRequestId)
                    put("pendingAgeMillis", cache.pendingAgeMillis)
                    put("lastCompletedRequestId", cache.lastCompletedRequestId)
                    put("lastRequestDurationMillis", cache.lastRequestDurationMillis)
                    put("lastResultTextLength", cache.lastResultTextLength)
                    put("lastResultStatus", cache.lastResultStatus)
                } } ?: JsonNull)
            }
        } ?: JsonNull)
        put("eventChoice", result.eventChoiceSelection?.let { event -> buildJsonObject {
            put("eventId", event.event.id)
            put("optionCount", event.choices.size)
            put("trusted", event.trusted)
            put("choices", buildJsonArray {
                event.choices.forEach { visual -> add(buildJsonObject {
                    put("choiceId", visual.choice.id)
                    put("slot", visual.choice.slot)
                    put("label", visual.choice.name)
                    put("conditionType", visual.choice.conditionType)
                    put("conditionValue", visual.choice.conditionValue)
                    put("button", rectJson(visual.buttonRect))
                    put("buttonConfidence", visual.buttonConfidence)
                    put("enabledConfidence", visual.enabledConfidence)
                }) }
            })
        } } ?: JsonNull)
        put("eventChoiceDecision", when (val decision = state.eventChoiceDecision) {
            is LabyrinthEventChoiceDecision.Select -> buildJsonObject {
                put("type", "SELECT")
                put("eventId", decision.eventId)
                put("choiceId", decision.choiceId)
                put("utilityEstimated", decision.utilityEstimated)
                put("utility", if (decision.utilityEstimated) decision.utility else null)
                put("explanation", decision.explanation)
                put("button", rectJson(decision.buttonRect))
                put("actionSafe", decision.actionSafe)
                put("safetyNote", decision.safetyNote)
            }
            is LabyrinthEventChoiceDecision.Wait -> buildJsonObject {
                put("type", "WAIT")
                put("reason", decision.reason)
            }
            null -> JsonNull
        })
        put("elapsedMillis", result.elapsedMillis)
        put("stageMillis", result.stageMillis.toDiagnosticJson())
        put("nodeSearchMode", result.nodeSearchMode)
        put("nodeSearchWindowCount", result.nodeSearchWindowCount)
        put("nodeEvidenceSource", result.nodeEvidenceSource.name)
        put("nodeRevalidationCount", result.nodeRevalidationCount)
        put(
            "trace",
            buildJsonObject {
                val trace = state.frameTrace
                put("expectedPages", JsonArray(trace.expectedPages.map(::JsonPrimitive)))
                put("actionLabel", trace.actionLabel)
                put("actionRejectReason", trace.actionRejectReason)
                put("nodeTargetBlockId", trace.nodeTargetBlockId)
                put("nodeTargetColumn", trace.nodeTargetColumn)
                put("nodeSearchWindowCount", trace.nodeSearchWindowCount)
                put("nodeTrackerReliable", trace.nodeTrackerReliable)
                put("nodeTrackerWorldLeft", trace.nodeTrackerWorldLeft)
                put("nodeTargetExpectedX", trace.nodeTargetExpectedX)
            },
        )
        fun platformJson(matches: List<com.landosol.toolbox.labyrinth.node.FinalBossPlatformMatch>) =
            buildJsonArray {
                matches.forEach { match -> add(buildJsonObject {
                    put("left", match.labelRect.left)
                    put("top", match.labelRect.top)
                    put("width", match.labelRect.width)
                    put("height", match.labelRect.height)
                    put("confidence", match.confidence)
                    put("colorScore", match.colorScore)
                    put("purpleActivationScore", match.purpleActivationScore)
                    put("reliable", match.reliable)
                }) }
            }
        put("finalBossPlatforms", platformJson(result.finalBossPlatforms))
        put("finalBossPlatformCandidates", platformJson(result.finalBossPlatformCandidates))
        put("frameWidth", result.frameWidth)
        put("frameHeight", result.frameHeight)
        put(
            "frameAspectRatio",
            if (result.frameWidth > 0 && result.frameHeight > 0) {
                result.frameWidth.toDouble() / result.frameHeight.toDouble()
            } else {
                0.0
            },
        )
        put("receivedFrameCount", state.receivedFrameCount)
        put("recognizedFrameCount", state.frameCount)
        put("actionCount", state.actionCount)
        put("message", state.message)
        put("matchedFeatures", JsonArray(result.matchedFeatures.map(::JsonPrimitive)))
        put(
            "pageScores",
            buildJsonObject {
                result.observation.stateScores.entries
                    .sortedByDescending { it.value }
                    .forEach { (key, value) -> put(key.name, value) }
            },
        )
        put(
            "anchorScores",
            buildJsonObject {
                result.observation.anchorScores.values.entries
                    .sortedByDescending { it.value }
                    .forEach { (key, value) -> put(key, value) }
            },
        )
        put(
            "boxes",
            buildJsonArray {
                presentation.boxes.forEach { box ->
                    add(
                        buildJsonObject {
                            put("left", box.left.toDouble())
                            put("top", box.top.toDouble())
                            put("width", box.width.toDouble())
                            put("height", box.height.toDouble())
                            put("label", box.label)
                            put("recognized", box.recognized)
                            put("selected", box.selected)
                        },
                    )
                }
            },
        )
        put("initial1088RefinementContext", result.initial1088RefinementContext?.let {
            labyrinthInitial1088ContextPayload(it).toDiagnosticJson()
        } ?: JsonNull)
        put("initial1088Recovery", state.initial1088Recovery?.let {
            labyrinthInitial1088RecoveryPayload(it).toDiagnosticJson()
        } ?: JsonNull)
        put("initial1088Refinement", buildJsonArray {
            result.openingCharacterMatches.forEach { character ->
                character.initial1088RefinementEvidence?.let { evidence ->
                    add(labyrinthInitial1088RefinementPayload(character.slotId, evidence,
                        result.initial1088RefinementContext).toDiagnosticJson())
                }
            }
        })
        put(
            "openingCharacters",
            buildJsonArray {
                result.openingCharacterMatches.forEach { character ->
                    add(
                        buildJsonObject {
                            put("slot", character.slotId)
                            put("name", character.displayName)
                            put("id", character.characterId)
                            put("suspectedName", character.suspectedDisplayName)
                            put("suspectedId", character.suspectedCharacterId)
                            put("attribute", character.detectedAttribute?.label)
                            put("confidence", character.confidence)
                            put("margin", character.rivalMargin)
                            put("trusted", character.trusted)
                            put("selected", character.selected)
                        },
                    )
                }
            },
        )
        put(
            "openingViewport",
            result.openingCharacterSelection?.let { viewport ->
                buildJsonObject {
                    put("state", viewport.recognitionState.name)
                    put("revision", viewport.viewportRevision)
                    put("filter", viewport.currentFilter.label)
                    put("scrollbarVisible", viewport.scrollbar.visible)
                    put("scrollable", viewport.scrollbar.canScroll)
                    put("scrollPosition", viewport.scrollbar.position)
                    put("visibleCharacterCount", viewport.visibleCharacters.size)
                }
            } ?: JsonNull,
        )
        put(
            "nodeRelicStacks",
            buildJsonArray {
                result.nodeRelicStackObservation?.entries.orEmpty().forEach { entry ->
                    add(
                        buildJsonObject {
                            put("attribute", entry.attribute)
                            put("stacks", entry.stacks)
                            put("confidence", entry.iconConfidence)
                            put("evidence", entry.evidenceText)
                        },
                    )
                }
            },
        )
        put(
            "relicChoices",
            buildJsonArray {
                result.relicChoiceSelection?.choices.orEmpty().forEach { relic ->
                    add(
                        buildJsonObject {
                            put("name", relic.displayName ?: relic.suspectedDisplayName)
                            put("attribute", relic.attribute ?: relic.suspectedAttribute)
                            put("bonus", relic.attributeBonus)
                            put("currentStacks", relic.currentMarkStacks)
                            put("currentStacksEvidence", relic.currentMarkStacksEvidenceText)
                            put("confidence", relic.confidence)
                            put("margin", relic.rivalMargin)
                            put("recognized", relic.recognized)
                        },
                    )
                }
            },
        )
        if (state.shopRefreshDiagnostics.isNotEmpty() || result.shopRefreshDialog != null) {
            put("shopRefresh", buildJsonObject {
                state.shopRefreshDiagnostics.forEach { (key, value) -> put(key, value) }
                put("page", result.observation.state.name)
                put("hasButton", result.nodeMoveConfirmation != null)
                result.shopRefreshDialog?.let { dlg ->
                    put("kind", dlg.kind.name)
                    put("fee", dlg.fee)
                    put("confirmed", dlg.confirmed)
                    put("evidenceId", dlg.evidenceId)
                    put("capturedAtMillis", dlg.capturedAtMillis)
                }
            })
        }
        put(
            "shop",
            result.shopObservation?.let { shop ->
                buildJsonObject {
                    put("dialogState", shop.dialogState.name)
                    put("coinBalance", shop.coinBalance)
                    put("coinBalanceConfirmed", shop.coinBalanceConfirmed)
                    put("availableItemCount", shop.availableItemCount)
                    put("recognizedButtonCount", shop.recognizedButtonCount)
                    put("refreshButtonEnabled", shop.refreshButtonEnabled)
                    put("refreshButtonEnabledEvidence", shop.refreshButtonEnabledEvidence)
                    put("refreshDialog", result.shopRefreshDialog?.let { dlg ->
                        buildJsonObject {
                            put("kind", dlg.kind.name)
                            put("fee", dlg.fee)
                            put("confirmed", dlg.confirmed)
                            put("capturedAtMillis", dlg.capturedAtMillis)
                            put("evidenceId", dlg.evidenceId)
                        }
                    } ?: JsonNull)
                    put(
                        "items",
                        buildJsonArray {
                            shop.items.forEach { item ->
                                val relic = item.relicMatch
                                add(
                                    buildJsonObject {
                                        put("slot", item.slotId)
                                        put("purchasable", item.purchasable)
                                        put("status", item.status.name)
                                        put("kind", item.kind.name)
                                        put("titleText", item.titleText)
                                        put("roleImprintLabel", item.roleImprintLabel)
                                        put("titleEvidenceId", item.titleEvidenceId)
                                        put("categoryState", item.categoryState.name)
                                        put("categoryAttempt", item.categoryAttempt)
                                        put("buyButtonScore", item.buyButtonScore)
                                        put("buyButtonEnabledEvidence", item.buyButtonEnabledEvidence)
                                        put("name", relic?.displayName ?: relic?.suspectedDisplayName)
                                        put("relicId", relic?.relicId ?: relic?.suspectedRelicId)
                                        put("attribute", relic?.attribute ?: relic?.suspectedAttribute)
                                        put("relicConfidence", relic?.confidence ?: 0.0)
                                        put("relicMargin", relic?.rivalMargin ?: 0.0)
                                        put("relicRecognized", relic?.recognized ?: false)
                                    },
                                )
                            }
                        },
                    )
                    put(
                        "purchaseCandidate",
                        shop.purchaseCandidate?.let { candidate ->
                            buildJsonObject {
                                put("relicId", candidate.relicId)
                                put("name", candidate.displayName)
                                put("confidence", candidate.confidence)
                                put("margin", candidate.rivalMargin)
                            }
                        } ?: JsonNull,
                    )
                }
            } ?: JsonNull,
        )
        fun iconCandidatesJson(candidates: List<com.landosol.toolbox.labyrinth.vision.LabyrinthCharacterIconCandidate>) =
            buildJsonArray {
                candidates.take(3).forEach { c ->
                    add(buildJsonObject {
                        put("id", c.characterId)
                        put("name", c.displayName)
                        put("variant", c.iconVariant)
                        put("confidence", c.confidence)
                    })
                }
            }
        put(
            "characters",
            buildJsonArray {
                result.characterMatches.forEach { character ->
                    add(
                        buildJsonObject {
                            put("slotId", character.slotId)
                            put("rect", rectJson(character.screenRect))
                            put("name", character.displayName ?: character.suspectedDisplayName)
                            put("id", character.characterId ?: character.suspectedCharacterId)
                            put("confidence", character.confidence)
                            put("margin", character.rivalMargin)
                            put("trusted", character.trusted)
                            put("nameEvidence", character.nameEvidenceText)
                            put("nameEvidenceScore", character.nameEvidenceScore)
                            put("nameEvidenceMargin", character.nameEvidenceMargin)
                            put("nameAssisted", character.nameAssisted)
                            put("iconCandidates", iconCandidatesJson(character.iconCandidates))
                        },
                    )
                }
            },
        )
        put(
            "battleTeam",
            result.battleTeamSelection?.let { team ->
                fun battleMemberJson(m: com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch) =
                    buildJsonObject {
                        put("slotId", m.slotId)
                        put("rect", rectJson(m.screenRect))
                        put("id", m.characterId ?: m.suspectedCharacterId)
                        put("name", m.displayName ?: m.suspectedDisplayName)
                        put("confidence", m.confidence)
                        put("margin", m.rivalMargin)
                        put("trusted", m.trusted)
                        put("selected", m.selected)
                        put("iconCandidates", iconCandidatesJson(m.iconCandidates))
                    }
                buildJsonObject {
                    put("recognitionState", team.recognitionState.name)
                    put("viewportRevision", team.viewportRevision)
                    put("currentFilter", team.currentFilter.label)
                    put("bossTeamIndex", team.bossTeamIndex)
                    put("scrollbarPosition", team.scrollbar.position)
                    put("scrollbarVisible", team.scrollbar.visible)
                    put("visibleCharacters", buildJsonArray {
                        team.visibleCharacters.forEach { add(battleMemberJson(it)) }
                    })
                    put("selectedCharacters", buildJsonArray {
                        team.selectedCharacters.forEach { add(battleMemberJson(it)) }
                    })
                }
            } ?: JsonNull,
        )
        put(
            "exEncounter",
            result.exEncounter?.let { ex ->
                buildJsonObject {
                    put("challengeTitleText", ex.challengeTitleText)
                    put("challengeDifficultyResolved", ex.challengeDifficultyResolved)
                    put("extremeChallenge", ex.extremeChallenge)
                    put("multiMonsterLikely", ex.multiMonsterLikely)
                    put("specialDualLikely", ex.specialDualLikely)
                    put("monsterDetailOpen", ex.monsterDetailOpen)
                    put("encounterId", ex.encounterId)
                    put("encounterName", ex.encounterName)
                    put("trusted", ex.trusted)
                }
            } ?: JsonNull,
        )
        put(
            "modals",
            buildJsonObject {
                put("battleFailure", result.battleFailure?.let { f ->
                    buildJsonObject {
                        put("confidence", f.confidence)
                        put("layout", f.layout.name)
                    }
                } ?: JsonNull)
                put("battleEndConfirmation", result.battleEndConfirmation?.let { c ->
                    buildJsonObject {
                        put("stage", c.stage.name)
                        put("confidence", c.confidence)
                    }
                } ?: JsonNull)
                put("nodeMoveConfirmation", result.nodeMoveConfirmation?.let { m ->
                    buildJsonObject {
                        put("confidence", m.confidence)
                    }
                } ?: JsonNull)
                put("specialEquipment", result.specialEquipment?.let { s ->
                    buildJsonObject {
                        put("stage", s.stage?.name)
                        put("confidence", s.confidence)
                        put("equipConfirmEnabled", s.equipConfirmEnabled)
                        put("entryButtonMissReason", s.entryButtonMissReason)
                    }
                } ?: JsonNull)
            },
        )
        put(
            "nodeBindings",
            state.nodeBindings?.let { match ->
                buildJsonObject {
                    put("currentNodeId", match.currentNodeId)
                    put("nextNodeId", match.nextNode?.blockId)
                    put("logicalColumnOffset", match.logicalColumnOffset)
                    put("topologyAlignmentScore", match.topologyAlignmentScore)
                    put("visibleNodes", buildJsonArray {
                        match.visibleNodes.forEach { v ->
                            add(buildJsonObject {
                                put("blockId", v.blockId)
                                put("blockType", v.blockType)
                                put("detectedBlockType", v.detectedBlockType)
                                put("clickable", v.isClickable)
                                put("visualConfidence", v.visualConfidence)
                                put("typeConfidence", v.typeConfidence)
                                put("topologyConfidence", v.topologyConfidence)
                                put("bindingKind", v.topologyBindingKind?.name)
                                put("routeSemanticRepair", v.routeSemanticRepair)
                                put("rect", rectJson(v.screenRect))
                            })
                        }
                    })
                    put("conflicts", buildJsonArray {
                        match.conflicts.forEach { c ->
                            add(buildJsonObject {
                                put("blockId", c.blockId)
                                put("expectedType", c.expectedBlockType)
                                put("detectedType", c.detectedBlockType)
                                put("sourceClickable", c.sourceClickable)
                                put("confidence", c.confidence)
                                put("visualConfidence", c.visualConfidence)
                                put("topologyConfidence", c.topologyConfidence)
                                put("rect", rectJson(c.screenRect))
                            })
                        }
                    })
                    put("topology", buildJsonArray {
                        match.topologyMappings.forEach { t ->
                            add(buildJsonObject {
                                put("blockId", t.blockId)
                                put("logicalColumn", t.logicalColumn)
                                put("visualColumn", t.visualColumn)
                                put("visualRow", t.visualRow)
                                put("bindingKind", t.bindingKind.name)
                                put("topologyConfidence", t.topologyConfidence)
                                put("clickable", t.isClickable)
                            })
                        }
                    })
                }
            } ?: JsonNull,
        )
        put("incidentCount", incidentCount())
        put("ocrHealth", ocrHealthSource?.let { source ->
            runCatching { source().toDiagnosticJson() }.getOrNull()
        } ?: JsonNull)
        put(
            "nodes",
            buildJsonArray {
                result.nodeClassifications.forEach { node ->
                    add(
                        buildJsonObject {
                            put("column", node.column)
                            put("row", node.row)
                            put("type", node.blockType)
                            put("confidence", node.confidence)
                            put("typeConfidence", node.typeConfidence)
                            put("activationScore", maxOf(node.cyanGlowScore, node.purpleGlowScore))
                            node.templateId?.let { put("templateId", it) }
                            put("clickable", node.isClickable)
                        },
                    )
                }
            },
        )
    }

    private companion object {
        const val LOG_TAG = "LabyrinthDiagnosticsRecorder"
        const val STATE_HISTORY_LIMIT = 600
        const val MAX_INCIDENT_COUNT = 10
        const val MAX_INCIDENT_BYTES = 30L * 1024 * 1024
        const val INCIDENT_COOLDOWN_MILLIS = 5_000L
        val DYNAMIC_NUMBER_PATTERN = Regex("\\d+")
        val STALL_NO_PROGRESS_PATTERN = Regex("连续\\d+秒无进展")
        val ACTION_NO_RETURN_PATTERN = Regex("超过\\d+秒未返回")
        val DIALOG_NOT_CLOSED_PATTERN = Regex("持续\\d+秒未关闭")
    }
}
