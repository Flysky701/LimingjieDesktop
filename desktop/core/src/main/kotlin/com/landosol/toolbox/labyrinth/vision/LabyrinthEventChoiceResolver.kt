package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.core.AppContext
import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.gamedata.EventChoiceResource
import com.landosol.toolbox.gamedata.EventResource
import com.landosol.toolbox.labyrinth.kernel.event.GameEventCatalogRegistry
import com.landosol.toolbox.labyrinth.labyrinthSingleChoiceEventButtonRect
import java.util.UUID
import com.landosol.toolbox.gamedata.LabyrinthEventOcrDocument
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

data class LabyrinthEventRecognitionData(
    val events: List<EventResource>,
    val ocr: LabyrinthEventOcrDocument,
)

class LabyrinthEventRecognitionDataLoader(
    private val context: AppContext,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    fun load(): LabyrinthEventRecognitionData {
        val eventDocument = context.assets.open(EVENTS_PATH).bufferedReader().use { reader ->
            json.decodeFromString<EventCategoryDocument>(reader.readText())
        }
        val ocrDocument = context.assets.open(OCR_PATH).bufferedReader().use { reader ->
            json.decodeFromString<LabyrinthEventOcrDocument>(reader.readText())
        }
        require(eventDocument.schemaVersion == 1 && eventDocument.events.isNotEmpty()) {
            "事件目录为空或版本不受支持"
        }
        return LabyrinthEventRecognitionData(eventDocument.events, ocrDocument)
    }

    @Serializable
    private data class EventCategoryDocument(
        val schemaVersion: Int = 1,
        val events: List<EventResource> = emptyList(),
    )

    private companion object {
        const val ROOT = "resource-packs/cn-bilibili"
        const val EVENTS_PATH = "$ROOT/events.placeholder.json"
        const val OCR_PATH = "$ROOT/labyrinth-event-ocr.json"
    }
}

/**
 * Asynchronous Chinese-OCR fallback for event pages. It can promote an otherwise UNKNOWN frame
 * to EVENT_CHOICE, but [LabyrinthEventChoiceObservation.trusted] becomes true only after the same
 * catalog event is observed repeatedly. Button pixel evidence remains a separate click gate.
 */
class LabyrinthEventChoiceResolver(
    private val data: LabyrinthEventRecognitionData,
    private val submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readAsync,
    private val eventChoiceOverrides: Map<String, String> = emptyMap(),
    private val eventCustomizationEnabled: Boolean = false,
    private val catalogSource: ((List<EventResource>) -> GameEventCatalogRegistry)? = null,
    private val readUnknownOptionText: () -> Boolean = { false },
    private val elapsedMillis: () -> Long = MonotonicClock::elapsedRealtime,
) {
    private var fullOcrFallback = false
    private var catalog = catalogSource?.invoke(data.events)
    private var recognizer = LabyrinthEventTextRecognizer(data.events, catalogRegistry = catalog)
    private var lastFullMatch: Pair<String, LabyrinthEventTextMatch>? = null
    private var customTitleEvents = titleEvents()
    private fun titleEvents() = if (eventCustomizationEnabled) {
        recognizer.customTitleEvents(eventChoiceOverrides)
    } else emptyList()
    private val layoutMapper = LabyrinthEventLayoutMapper(data.ocr.layouts)
    private val ocrCache = LabyrinthEventOcrCache()
    private var unknownPageId: String? = null
    private var slotCaches = emptyList<LabyrinthEventOcrCache>()
    private var nextSlotRead = 0
    private var lastEventId: String? = null
    private var lastCompleteLayoutCount: Int? = null
    private var visibleTitleFingerprint: Long? = null
    private var previousSceneEpoch = 0L
    private var previousSubmittedAt = Long.MIN_VALUE
    private var stableFrames = 0
    // Shared by main and slot reads, including obsolete work still occupying the engine.
    private var inFlight: Pair<LabyrinthEventOcrCache, Long>? = null
    private var lastOcrRequestAtMillis = Long.MIN_VALUE

    @Synchronized
    fun resolve(
        bitmap: NativeBitmap,
        result: LabyrinthEntryFrameResult,
        sceneEpoch: Long = 0L,
        submittedAt: Long = Long.MIN_VALUE,
        capturedAt: Long = Long.MAX_VALUE,
    ): LabyrinthEntryFrameResult {
        if (sceneEpoch != previousSceneEpoch || submittedAt != previousSubmittedAt) {
            clearPageState()
            previousSceneEpoch = sceneEpoch
            previousSubmittedAt = submittedAt
        }
        if (capturedAt <= submittedAt) return result.copy(
            eventOcrDiagnostics = LabyrinthEventOcrDiagnostics("PRE_SUBMISSION_FRAME"),
        )
        val current = catalogSource?.invoke(data.events)
        if (current !== catalog) {
            clearPageState()
            catalog = current
            recognizer = LabyrinthEventTextRecognizer(data.events, catalogRegistry = current)
            customTitleEvents = titleEvents()
        }
        if (result.nodeMoveConfirmation != null || result.observation.state !in ELIGIBLE_STATES) {
            clearPageState()
            return result.copy(eventOcrDiagnostics = LabyrinthEventOcrDiagnostics("INELIGIBLE_PAGE_OR_MOVE_DIALOG"))
        }
        // UNKNOWN occurs during many unrelated animations.  Infer the visible option count from
        // the calibrated blue buttons instead of merely asking whether *any* layout overlaps blue
        // pixels.  This also lets OCR use the matching layout's tighter text bounds.
        val confidencesByOptionCount = (1..3).associateWith { optionCount ->
            val rects = layoutMapper.buttonRects(optionCount, bitmap.width, bitmap.height)
            if (rects.size != optionCount) emptyList()
            else rects.map { rect -> blueButtonConfidence(bitmap, rect) }
        }
        val hasAnyEventButtonEvidence = confidencesByOptionCount.values
            .flatten()
            .any { it >= MINIMUM_EVENT_BUTTON_CANDIDATE }
        if (!hasAnyEventButtonEvidence) {
            clearPageState()
            return result.copy(eventOcrDiagnostics = LabyrinthEventOcrDiagnostics(
                "NO_BUTTON_EVIDENCE", buttonConfidencesByOptionCount = confidencesByOptionCount,
            ))
        }
        val completeLayoutCount = labyrinthCompleteEventLayoutCount(
            confidencesByOptionCount = confidencesByOptionCount,
            minimumButtonConfidence = MINIMUM_EVENT_BUTTON_CANDIDATE,
        )
        // The same template is searched in the two side slots too. Only its centered
        // position is corroborating evidence for the single-card layout.
        val singleChoiceAnchored = labyrinthSingleChoiceEventButtonRect(result)?.let { button ->
            layoutMapper.buttonRects(1, bitmap.width, bitmap.height).singleOrNull()?.let { slot ->
                button.left + button.width / 2 in slot.left until slot.left + slot.width &&
                    button.top + button.height / 2 in slot.top until slot.top + slot.height
            }
        } == true
        val titleLayoutCount = when {
            singleChoiceAnchored -> 1
            completeLayoutCount != null -> completeLayoutCount
            result.observation.state == LabyrinthEntryPageState.EVENT_CHOICE -> 3
            else -> null
        }
        val currentTitleFingerprint = titleLayoutCount
            ?.let { layoutMapper.titleBounds(it, bitmap.width, bitmap.height) }
            ?.let { titleTextSignature(bitmap, it) }
        val previousTitle = visibleTitleFingerprint
        val titleChanged = when {
            currentTitleFingerprint == null && previousTitle == null -> false
            currentTitleFingerprint == null || previousTitle == null -> true
            else -> !LabyrinthEventOcrCache.isSimilarTitleFingerprint(currentTitleFingerprint, previousTitle)
        }
        if (titleChanged) {
            clearPageState()
            visibleTitleFingerprint = currentTitleFingerprint
        }
        // Probe only complete two-choice pages. Other layouts retain full catalog OCR.
        val titleOnly = !singleChoiceAnchored && customTitleEvents.isNotEmpty() && !fullOcrFallback && completeLayoutCount == 2
        val cropRect = (if (titleOnly) {
            layoutMapper.titleBounds(2, bitmap.width, bitmap.height)
        } else if (singleChoiceAnchored) {
            // Keep all possible options in view even when blue scenery changes the inferred count.
            layoutMapper.ocrBounds(3, bitmap.width, bitmap.height)
        } else {
            completeLayoutCount?.takeIf { it > 1 }
                ?.let { optionCount -> layoutMapper.ocrBounds(optionCount, bitmap.width, bitmap.height) }
        }) ?: ReferenceFitMapper.map(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = OCR_REFERENCE_RECT,
        ) ?: return result.copy(eventOcrDiagnostics = LabyrinthEventOcrDiagnostics("INVALID_CROP"))
        val customTitleScope = titleOnly
        val fingerprint = if (titleOnly) {
            currentTitleFingerprint ?: titleTextSignature(bitmap, cropRect)
        } else differenceHash(bitmap, cropRect)
        val key = LabyrinthEventOcrCache.Key(
            fingerprint = fingerprint,
            rect = cropRect,
            titleFingerprint = currentTitleFingerprint,
            singleChoiceAnchored = singleChoiceAnchored,
        )
        val lookup = ocrCache.lookup(key, elapsedMillis())
        val diagnostic = LabyrinthEventOcrDiagnostics(
            status = "CACHE_LOOKUP",
            cropRect = cropRect,
            fingerprint = java.lang.Long.toHexString(fingerprint),
            titleFingerprint = currentTitleFingerprint?.let(java.lang.Long::toHexString),
            completeLayoutCount = completeLayoutCount,
            buttonConfidencesByOptionCount = confidencesByOptionCount,
            cache = lookup.diagnostics,
        )
        // Match only cached text here; reuse still requires current-frame/request-source evidence.
        val titleMatch = if (customTitleScope) {
            lookup.text?.let { recognizer.recognizeCustomTitle(it, customTitleEvents) }
        } else null
        // Anchor title similarity to the immutable page baseline so two frames each within <=2 bits
        // of the baseline cannot falsely reject each other via triangle-inequality drift (3..4 bits).
        val baselineTitle = visibleTitleFingerprint
        val sameBaselineTitle = lookup.diagnostics.status == "HIT" &&
            baselineTitle != null &&
            currentTitleFingerprint != null &&
            lookup.requestTitleFingerprint != null &&
            LabyrinthEventOcrCache.isSimilarTitleFingerprint(lookup.requestTitleFingerprint, baselineTitle) &&
            LabyrinthEventOcrCache.isSimilarTitleFingerprint(currentTitleFingerprint, baselineTitle)
        val sameEventTitle = lookup.sameEventTitle || sameBaselineTitle
        val sameSingleChoiceTitle = lookup.sameSingleChoiceTitle ||
            (sameBaselineTitle && singleChoiceAnchored && lookup.requestSingleChoiceAnchored)
        // Full-crop OCR tolerates animated Chibi/background jitter within cache HIT (<=8-bit dHash)
        // whenever the event title signature matches. A single centered button also overlaps the
        // three-choice calibration; blue scenery in side slots must not invalidate a sole choice.
        val fullOcrReusable = !titleOnly && (
            sameEventTitle ||
                sameSingleChoiceTitle ||
                (currentTitleFingerprint == null && lookup.sameInput)
        )
        val catalogMatch = if (fullOcrReusable) lookup.text?.let { text ->
            lastFullMatch?.takeIf { it.first == text }?.second ?: recognizer.recognize(text).also {
                lastFullMatch = text to it
            }
        } else null
        val sameSingleChoice = sameSingleChoiceTitle && catalogMatch?.trusted == true &&
            catalogMatch.event?.id in recognizer.uniqueSingleChoiceIds
        val matchedEvent = catalogMatch?.event
        val matchedLayoutSupported = matchedEvent != null &&
            matchedEvent.choices.size >= 2 &&
            confidencesByOptionCount[matchedEvent.choices.size]?.let { scores ->
                scores.size == matchedEvent.choices.size &&
                    scores.all { it >= MINIMUM_EVENT_BUTTON_CANDIDATE }
            } == true
        val fullLayoutConsistent = when {
            titleOnly -> false
            lookup.sameInput -> true
            sameSingleChoice -> true
            matchedEvent == null -> true
            // Single-choice events must prove the centered anchor (or exact frame match)
            // rather than bypassing singleChoiceAnchored via completeLayoutCount == 1.
            matchedEvent.choices.size == 1 -> sameSingleChoiceTitle
            completeLayoutCount != null -> matchedEvent.choices.size == completeLayoutCount || matchedLayoutSupported
            else -> result.observation.state == LabyrinthEntryPageState.EVENT_CHOICE &&
                sameEventTitle && catalogMatch?.trusted == true
        }
        val titleInputAccepted = titleOnly && (lookup.sameInput || sameEventTitle)
        val inputAccepted = if (titleOnly) titleInputAccepted else (fullOcrReusable && fullLayoutConsistent)
        val scopedReuseAccepted = canReuseLabyrinthEventOcrText(
            lookup = lookup,
            customTitleScope = customTitleScope,
            currentTitleFingerprint = currentTitleFingerprint,
            titleMatch = titleMatch,
            titleBaselineMatched = sameBaselineTitle,
        )
        val observedText = lookup.text.takeIf { inputAccepted && scopedReuseAccepted }
        val reuseRejectReason = if (lookup.text != null && observedText == null) {
            when {
                titleOnly && !titleInputAccepted -> "TITLE_FINGERPRINT_MISMATCH"
                titleOnly && !scopedReuseAccepted -> "CUSTOM_TITLE_REUSE_BLOCKED"
                !titleOnly && !fullOcrReusable ->
                    if (currentTitleFingerprint == null) "MISSING_TITLE_FINGERPRINT" else "EVENT_TITLE_MISMATCH"
                !titleOnly && !fullLayoutConsistent -> when {
                    matchedEvent?.choices?.size == 1 -> "SINGLE_CHOICE_ANCHOR_REQUIRED"
                    completeLayoutCount == null -> "INCOMPLETE_LAYOUT_UNTRUSTED"
                    else -> "LAYOUT_COUNT_MISMATCH:${matchedEvent?.choices?.size}vs$completeLayoutCount"
                }
                !scopedReuseAccepted -> "SCOPED_REUSE_BLOCKED"
                else -> "REUSE_REJECTED"
            }
        } else null
        if (observedText == null) {
            // Failed/empty/expired title probes have a bounded exit to full OCR.
            val completedWithoutText = lookup.diagnostics.pendingRequestId == null &&
                lookup.diagnostics.lastCompletedRequestId != null &&
                lookup.diagnostics.lastResultStatus in setOf("EMPTY_TEXT", "FAILED_OR_UNAVAILABLE")
            val titleTimedOut = (lookup.diagnostics.pendingAgeMillis ?: 0L) >= 5_000L
            val transientOcrRefresh = result.observation.state == LabyrinthEntryPageState.EVENT_CHOICE &&
                completeLayoutCount != null &&
                (completeLayoutCount == lastCompleteLayoutCount || singleChoiceAnchored && lastCompleteLayoutCount == 1) &&
                !completedWithoutText &&
                !titleTimedOut &&
                !titleOnly
            if (!transientOcrRefresh) {
                lastEventId = null
                lastCompleteLayoutCount = null
                stableFrames = 0
            }
            if (titleOnly && (completedWithoutText || titleTimedOut)) {
                fullOcrFallback = true
                ocrCache.clear()
                return result.copy(eventOcrDiagnostics = diagnostic.copy(status = "TITLE_FALLBACK"))
            }
            if (completedWithoutText) {
                val scheduled = schedule(bitmap, key)
                return result.copy(eventOcrDiagnostics = diagnostic.copy(
                    status = "OCR_UNAVAILABLE",
                    requestScheduled = scheduled,
                ))
            }
            // Avoid flooding the OCR queue with full-screen fallback crops on noisy UNKNOWN frames
            // when no complete calibrated event button layout is visible.
            val scheduled = if (result.observation.state == LabyrinthEntryPageState.EVENT_CHOICE || completeLayoutCount != null) {
                schedule(bitmap, key)
            } else {
                false
            }
            return result.copy(eventOcrDiagnostics = diagnostic.copy(
                status = if (titleOnly) "TITLE_WAITING_OCR" else "WAITING_OCR",
                requestScheduled = scheduled,
                reuseRejectReason = reuseRejectReason,
                candidateEventId = if (reuseRejectReason != null) (titleMatch ?: catalogMatch)?.event?.id else null,
                rawText = if (reuseRejectReason != null) lookup.text?.take(MAX_DIAGNOSTIC_TEXT_LENGTH) else null,
            ))
        }

        // Full OCR can recover a title without needing regional arena reward digits.
        val familyMatched = titleMatch?.event != null
        val match = if (titleOnly) requireNotNull(titleMatch)
            else requireNotNull(catalogMatch)
        val event = match.event ?: run {
            if (titleOnly) {
                lastEventId = null
                lastCompleteLayoutCount = null
                stableFrames = 0
                fullOcrFallback = true
                ocrCache.clear()
                return result.copy(eventOcrDiagnostics = diagnostic.copy(
                    status = "TITLE_FALLBACK", rawText = observedText.take(MAX_DIAGNOSTIC_TEXT_LENGTH),
                    candidateScore = match.score, rivalMargin = match.margin,
                ))
            }
            // An unmatched OCR block on an UNKNOWN animation cannot establish an event page.
            // Only a verified event page and a complete layout supply actionable slot geometry.
            if (result.observation.state == LabyrinthEntryPageState.EVENT_CHOICE && completeLayoutCount != null) {
                val id = "ocr/$completeLayoutCount/" + UUID.nameUUIDFromBytes(observedText.toByteArray(Charsets.UTF_8))
                observeOcr(id, completeLayoutCount, lookup)
                val scheduled = stableFrames < REQUIRED_STABLE_FRAMES && schedule(bitmap, key)
                val descriptions = if (readUnknownOptionText()) unknownChoiceDescriptions(bitmap, id, completeLayoutCount) else emptyList()
                val visuals = layoutMapper.buttonRects(completeLayoutCount, bitmap.width, bitmap.height).mapIndexed { index, rect ->
                    val choice = EventChoiceResource(id = "$id/${index + 1}", slot = index + 1, name = "选项${index + 1}",
                        description = descriptions.getOrNull(index).orEmpty())
                    LabyrinthEventChoiceVisual(choice, rect, blueButtonConfidence(bitmap, rect), enabledButtonConfidence(bitmap, rect))
                }
                val unknown = EventResource(id = id, name = observedText.lineSequence().first().take(100), choices = visuals.map { it.choice })
                return result.copy(eventChoiceSelection = LabyrinthEventChoiceObservation(unknown, visuals, observedText,
                    result.observation.confidence, 0.0, stableFrames, stableFrames >= REQUIRED_STABLE_FRAMES, catalogMatched = false, sourceCatalog = catalog),
                    eventOcrDiagnostics = diagnostic.copy(status = "NO_CATALOG_MATCH", rawText = observedText.take(MAX_DIAGNOSTIC_TEXT_LENGTH),
                        stableFrames = stableFrames, requestScheduled = scheduled))
            }
            lastEventId = null
            lastCompleteLayoutCount = null
            stableFrames = 0
            val scheduled = schedule(bitmap, key)
            return result.copy(eventOcrDiagnostics = diagnostic.copy(
                status = "NO_CATALOG_MATCH", requestScheduled = scheduled,
                rawText = observedText.take(MAX_DIAGNOSTIC_TEXT_LENGTH),
                candidateScore = match.score, rivalMargin = match.margin,
            ))
        }
        unknownPageId = null
        if (match.trusted) {
            observeOcr(
                event.id,
                if (sameSingleChoice || (event.choices.size == 1 && singleChoiceAnchored)) 1 else completeLayoutCount,
                lookup,
            )
        } else stableFrames = 0
        val orderedChoices = event.choices.sortedBy { it.slot }
        val buttonRects = layoutMapper.buttonRects(orderedChoices.size, bitmap.width, bitmap.height)
        if (buttonRects.size != orderedChoices.size) return result.copy(eventOcrDiagnostics = diagnostic.copy(
            status = "BUTTON_MAPPING_FAILED", candidateEventId = event.id, stableFrames = stableFrames,
        ))
        val visuals = orderedChoices.zip(buttonRects).map { (choice, rect) ->
            LabyrinthEventChoiceVisual(
                choice = choice,
                buttonRect = rect,
                buttonConfidence = blueButtonConfidence(bitmap, rect),
                enabledConfidence = enabledButtonConfidence(bitmap, rect),
            )
        }
        val layoutConfirmed = !familyMatched || completeLayoutCount == 2
        val trusted = match.trusted && layoutConfirmed && stableFrames >= REQUIRED_STABLE_FRAMES
        val scheduled = when {
            !match.trusted -> schedule(bitmap, key)
            stableFrames < REQUIRED_STABLE_FRAMES -> schedule(bitmap, key)
            else -> false
        }
        val eventObservation = LabyrinthEventChoiceObservation(
            event = event,
            choices = visuals,
            rawText = observedText,
            confidence = match.score,
            rivalMargin = match.margin,
            stableFrames = stableFrames,
            trusted = trusted,
            sourceCatalog = catalog,
        )
        val anchorScore = match.score.coerceIn(0.0, 1.0)
        val updatedAnchors = LabyrinthAnchorScores(
            result.observation.anchorScores.values + mapOf(
                EntryAnchorId.EVENT_CHOICE_TITLE to match.titleScore.coerceIn(0.0, 1.0),
                EntryAnchorId.EVENT_CHOICE_INSTRUCTION to match.choiceScore.coerceIn(0.0, 1.0),
                EntryAnchorId.EVENT_CHOICE_OPTION to anchorScore,
            ),
        )
        return result.copy(
            observation = result.observation.copy(
                state = LabyrinthEntryPageState.EVENT_CHOICE,
                confidence = anchorScore,
                stateScores = result.observation.stateScores +
                    (LabyrinthEntryPageState.EVENT_CHOICE to anchorScore),
                anchorScores = updatedAnchors,
                reason = if (trusted) {
                    "事件OCR已稳定匹配 ${event.id}"
                } else {
                    "事件OCR候选 ${event.id}，等待重复确认"
                },
            ),
            matchedFeatures = (result.matchedFeatures + EVENT_OCR_FEATURE).distinct(),
            eventChoiceSelection = eventObservation,
            eventOcrDiagnostics = diagnostic.copy(
                status = if (familyMatched) {
                    if (trusted) "TITLE_TRUSTED_MATCH" else "TITLE_CANDIDATE_MATCH"
                } else {
                    if (trusted) "TRUSTED_MATCH" else "CANDIDATE_MATCH"
                },
                requestScheduled = scheduled,
                rawText = observedText.take(MAX_DIAGNOSTIC_TEXT_LENGTH),
                candidateEventId = event.id,
                candidateScore = match.score,
                rivalMargin = match.margin,
                stableFrames = stableFrames,
                trusted = trusted,
            ),
        )
    }

    private fun observeOcr(eventId: String, layoutCount: Int?, lookup: LabyrinthEventOcrCache.Lookup) {
        if (lastEventId != eventId || lastCompleteLayoutCount != layoutCount) stableFrames = 0
        if (ocrCache.consumeFresh(lookup)) stableFrames++
        lastEventId = eventId
        lastCompleteLayoutCount = layoutCount
    }

    private fun unknownChoiceDescriptions(bitmap: NativeBitmap, id: String, count: Int): List<String?> {
        val rects = layoutMapper.optionBounds(count, bitmap.width, bitmap.height)
        if (rects.isEmpty()) return emptyList()
        if (unknownPageId != id) {
            unknownPageId = id
            slotCaches = List(count) { LabyrinthEventOcrCache() }
            nextSlotRead = 0
        }
        val now = elapsedMillis()
        val keys = rects.map { LabyrinthEventOcrCache.Key(differenceHash(bitmap, it), it) }
        val texts = keys.mapIndexed { slot, key ->
            val lookup = slotCaches[slot].lookup(key, now)
            lookup.text.takeIf { lookup.diagnostics.status == "HIT" }
        }
        // One extra submission per detail frame, only for a policy which needs slot-local text.
        for (offset in rects.indices) {
            val slot = (nextSlotRead + offset) % count
            if (texts[slot] == null && schedule(bitmap, keys[slot], slotCaches[slot])) {
                nextSlotRead = (slot + 1) % count
                break
            }
        }
        return texts
    }

    private fun schedule(
        bitmap: NativeBitmap,
        key: LabyrinthEventOcrCache.Key,
        cache: LabyrinthEventOcrCache = ocrCache,
    ): Boolean {
        val now = elapsedMillis()
        if (lastOcrRequestAtMillis != Long.MIN_VALUE) {
            val age = now - lastOcrRequestAtMillis
            if (age in 0 until MIN_OCR_RETRY_INTERVAL_MILLIS ||
                (inFlight != null && age in 0 until LabyrinthEventOcrCache.REQUEST_TIMEOUT_MILLIS)) return false
        }
        val requestId = cache.begin(key, now) ?: return false
        val request = cache to requestId
        inFlight = request
        lastOcrRequestAtMillis = now
        val rect = key.rect
        val crop = NativeBitmap.create(bitmap, rect.left, rect.top, rect.width, rect.height)
        AppLogger.d(LOG_TAG, "ocr-request id=$requestId elapsedMillis=$now crop=$rect fingerprint=${java.lang.Long.toHexString(key.fingerprint)}")
        runCatching {
            submitTextRead(crop) { text ->
                val completedAt = elapsedMillis()
                val applied = synchronized(this) {
                    if (inFlight == request) inFlight = null
                    cache.complete(requestId, text, completedAt)
                }
                AppLogger.d(LOG_TAG, "ocr-result id=$requestId applied=$applied elapsedMillis=$completedAt durationMillis=${completedAt - now} textLength=${text?.trim()?.length ?: 0}")
                if (!crop.isRecycled) crop.recycle()
            }
        }.onFailure {
            AppLogger.w(LOG_TAG, "ocr-request-failed id=$requestId", it)
            if (inFlight == request) inFlight = null
            cache.complete(requestId, null, elapsedMillis())
            if (!crop.isRecycled) crop.recycle()
        }
        return true
    }

    private fun enabledButtonConfidence(bitmap: NativeBitmap, rect: EntryPixelRect): Double =
        labyrinthEventEnabledButtonConfidence(rect) { x, y -> bitmap.getPixel(x, y) }

    private fun blueButtonConfidence(bitmap: NativeBitmap, rect: EntryPixelRect): Double =
        labyrinthEventBlueButtonConfidence(rect, bitmap::getPixel)

    /**
     * Block-averaged dark-ink gradient over the inner title pill band. Excludes the top banner
     * overlap and translucent rounded corners so animated cavern sparkles do not reset the page,
     * while distinct title text changes flip many bits.
     */
    private fun titleTextSignature(bitmap: NativeBitmap, rect: EntryPixelRect): Long {
        val insetLeft = (rect.left + (rect.width * TITLE_INSET_HORIZONTAL_RATIO).roundToInt())
            .coerceIn(rect.left, rect.left + rect.width - 1)
        val insetRight = (rect.left + rect.width - (rect.width * TITLE_INSET_HORIZONTAL_RATIO).roundToInt())
            .coerceIn(insetLeft + 1, rect.left + rect.width)
        val insetTop = (rect.top + (rect.height * TITLE_INSET_TOP_RATIO).roundToInt())
            .coerceIn(rect.top, rect.top + rect.height - 1)
        val insetBottom = (rect.top + rect.height - (rect.height * TITLE_INSET_BOTTOM_RATIO).roundToInt())
            .coerceIn(insetTop + 1, rect.top + rect.height)
        val width = insetRight - insetLeft
        val height = insetBottom - insetTop
        val cells = IntArray(TITLE_HASH_ROWS * TITLE_HASH_COLUMNS)
        val stepY = if (height >= 16) 2 else 1
        val stepX = if (width >= TITLE_HASH_COLUMNS * 2) 2 else 1
        for (row in 0 until TITLE_HASH_ROWS) {
            val y0 = insetTop + row * height / TITLE_HASH_ROWS
            val y1 = (insetTop + (row + 1) * height / TITLE_HASH_ROWS)
                .coerceAtLeast(y0 + 1)
                .coerceAtMost(insetBottom)
            for (col in 0 until TITLE_HASH_COLUMNS) {
                val x0 = insetLeft + col * width / TITLE_HASH_COLUMNS
                val x1 = (insetLeft + (col + 1) * width / TITLE_HASH_COLUMNS)
                    .coerceAtLeast(x0 + 1)
                    .coerceAtMost(insetRight)
                var inkSum = 0
                var count = 0
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val ink = TITLE_INK_CEILING - luminance(bitmap.getPixel(x, y))
                        if (ink > 0) inkSum += ink
                        count++
                        x += stepX
                    }
                    y += stepY
                }
                cells[row * TITLE_HASH_COLUMNS + col] = if (count > 0) (inkSum / count) / 2 else 0
            }
        }
        var output = 0L
        var bit = 0
        for (row in 0 until TITLE_HASH_ROWS) {
            val rowOffset = row * TITLE_HASH_COLUMNS
            for (col in 0 until TITLE_HASH_COLUMNS - 1) {
                if (cells[rowOffset + col] > cells[rowOffset + col + 1]) {
                    output = output or (1L shl bit)
                }
                bit++
            }
        }
        return output
    }

    private fun differenceHash(bitmap: NativeBitmap, rect: EntryPixelRect): Long {
        var output = 0L
        var bit = 0
        for (sampleY in 0 until HASH_ROWS) {
            val y = rect.top +
                (sampleY.toDouble() * (rect.height - 1) / (HASH_ROWS - 1)).roundToInt()
            for (sampleX in 0 until HASH_COLUMNS - 1) {
                val firstX = rect.left +
                    (sampleX.toDouble() * (rect.width - 1) / (HASH_COLUMNS - 1)).roundToInt()
                val secondX = rect.left +
                    ((sampleX + 1).toDouble() * (rect.width - 1) / (HASH_COLUMNS - 1)).roundToInt()
                if (luminance(bitmap.getPixel(firstX, y)) > luminance(bitmap.getPixel(secondX, y))) {
                    output = output or (1L shl bit)
                }
                bit++
            }
        }
        return output
    }

    private fun luminance(color: Int): Int {
        val red = color ushr 16 and 0xff
        val green = color ushr 8 and 0xff
        val blue = color and 0xff
        return (red * 299 + green * 587 + blue * 114 + 500) / 1000
    }

    private fun clearPageState() {
        lastFullMatch = null
        visibleTitleFingerprint = null
        unknownPageId = null
        slotCaches = emptyList()
        fullOcrFallback = false
        ocrCache.clear()
        lastEventId = null
        lastCompleteLayoutCount = null
        stableFrames = 0
    }

    private companion object {
        val ELIGIBLE_STATES = setOf(
            LabyrinthEntryPageState.UNKNOWN,
            LabyrinthEntryPageState.EVENT_CHOICE,
        )
        val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)
        val OCR_REFERENCE_RECT = EntryReferenceRect(150, 95, 1620, 750)
        const val EVENT_OCR_FEATURE = "entry.event_choice.ocr"
        const val REQUIRED_STABLE_FRAMES = 2
        const val HASH_COLUMNS = 9
        const val HASH_ROWS = 8
        const val TITLE_HASH_COLUMNS = 33
        const val TITLE_HASH_ROWS = 2
        const val TITLE_INSET_HORIZONTAL_RATIO = 0.06
        const val TITLE_INSET_TOP_RATIO = 0.22
        const val TITLE_INSET_BOTTOM_RATIO = 0.12
        const val TITLE_INK_CEILING = 160
        const val MINIMUM_EVENT_BUTTON_CANDIDATE = 0.12
        const val MIN_OCR_RETRY_INTERVAL_MILLIS = 1_500L
        const val MAX_DIAGNOSTIC_TEXT_LENGTH = 2_000
        const val LOG_TAG = "LabyrinthEventOcr"
    }
}

/** Only the three requested titles may tolerate crop animation; this never authorizes a click. */
internal fun canReuseLabyrinthEventOcrText(
    lookup: LabyrinthEventOcrCache.Lookup,
    customTitleScope: Boolean,
    currentTitleFingerprint: Long?,
    titleMatch: LabyrinthEventTextMatch?,
    titleBaselineMatched: Boolean = false,
): Boolean {
    if (lookup.text == null) return false
    if (!customTitleScope) return true
    if (lookup.diagnostics.status != "HIT") return false
    val requestTitle = lookup.requestTitleFingerprint
    val titleSimilar = titleBaselineMatched || (
        requestTitle != null && currentTitleFingerprint != null &&
            LabyrinthEventOcrCache.isSimilarTitleFingerprint(requestTitle, currentTitleFingerprint)
        )
    val distance = lookup.diagnostics.fingerprintDistance ?: return false
    val scopedMatch = titleMatch?.trusted == true &&
        titleMatch.event?.id in ANIMATED_CUSTOM_TITLE_EVENT_IDS
    if (scopedMatch) {
        // HIT enforces crop geometry, lifetime, and <=8-bit crop similarity;
        // title similarity tolerates <=2-bit title-pill noise while rejecting distinct titles.
        return titleSimilar
    }
    // Non-animated custom titles and non-custom 2-choice events (which must reach TITLE_FALLBACK)
    // tolerate <=2-bit title-signature noise (or <=4 bits when anchored to the same page baseline)
    // while still rejecting wider crop jitter.
    val maxTitleDistance = if (titleBaselineMatched) {
        LabyrinthEventOcrCache.MAX_TITLE_FINGERPRINT_DISTANCE * 2
    } else {
        LabyrinthEventOcrCache.MAX_TITLE_FINGERPRINT_DISTANCE
    }
    return distance == 0 || (titleSimilar && distance <= maxTitleDistance)
}

private val ANIMATED_CUSTOM_TITLE_EVENT_IDS = setOf(LabyrinthArenaEvent.ID, "2316", "3316")
