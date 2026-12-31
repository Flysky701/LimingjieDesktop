package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.desktop.shared.OcrRecognizedBox
import com.landosol.toolbox.vision.NativeBitmap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Asynchronous, non-blocking OCR resolver for pre-home entry redundancy screens.
 *
 * Uses a tiny 24x14 quantized luma thumbnail MAD check so subtle Live2D/background animations behind
 * a static modal do not throw away fresh OCR evidence, while real screen transitions immediately
 * invalidate any clickable target from the previous scene.
 */
class LabyrinthEntryRedundancyResolver(
    private val submitBoxesRead: (NativeBitmap, (List<OcrRecognizedBox>?) -> Unit) -> Unit =
        DesktopChineseRoleNameOcr::readBoxesAsync,
    private val shouldInspect: (LabyrinthEntryFrameResult) -> Boolean = { false },
    private val entryActionGeneration: () -> Long = { 0L },
    private val clock: () -> Long = MonotonicClock::elapsedRealtime,
    private val minIntervalMillis: Long = DEFAULT_MIN_INTERVAL_MILLIS,
    private val refreshSameSceneMillis: Long = DEFAULT_REFRESH_SAME_SCENE_MILLIS,
    private val postActionRefreshDelayMillis: Long = DEFAULT_POST_ACTION_REFRESH_DELAY_MILLIS,
    private val sceneChangeMadThreshold: Double = DEFAULT_SCENE_CHANGE_MAD_THRESHOLD,
    private val downloadCarryoverGraceMillis: Long = DEFAULT_DOWNLOAD_CARRYOVER_GRACE_MILLIS,
    private val maxOcrWidth: Int = DEFAULT_MAX_OCR_WIDTH,
) {
    private var generation = 0L
    private var evidenceSequence = 0L
    private var inFlight = false
    private var lastSubmittedAt = Long.MIN_VALUE
    private var lastSubmittedActionGeneration = Long.MIN_VALUE
    private var observedActionGeneration = Long.MIN_VALUE
    private var actionGenerationChangedAt = Long.MIN_VALUE
    private var lastSubmittedThumb: ByteArray? = null
    private var cachedObservation: LabyrinthEntryRedundancyObservation? = null
    private var cachedThumb: ByteArray? = null
    private var cachedAtClock = Long.MIN_VALUE

    @Synchronized
    fun clear() {
        if (cachedObservation == null && !inFlight && lastSubmittedAt == Long.MIN_VALUE) return
        generation++
        inFlight = false
        lastSubmittedAt = Long.MIN_VALUE
        lastSubmittedActionGeneration = Long.MIN_VALUE
        observedActionGeneration = Long.MIN_VALUE
        actionGenerationChangedAt = Long.MIN_VALUE
        lastSubmittedThumb = null
        cachedObservation = null
        cachedThumb = null
        cachedAtClock = Long.MIN_VALUE
    }

    @Synchronized
    fun resolve(
        bitmap: NativeBitmap,
        result: LabyrinthEntryFrameResult,
        capturedAtMillis: Long,
    ): LabyrinthEntryFrameResult {
        if (!isInspectable(bitmap, result)) {
            clear()
            return result.copy(entryRedundancy = null)
        }
        val currentThumb = sampleLumaThumbnail(bitmap)
        val now = clock()
        val cached = cachedObservation
        val sameAsCachedScene = cached != null && cachedThumb?.let { prev ->
            meanAbsDiff(prev, currentThumb) <= sceneChangeMadThreshold
        } == true

        // Any genuine scene change immediately discards stale clickable buttons from the old scene.
        // For DOWNLOAD_IN_PROGRESS (non-clickable wait), allow a brief carryover while fresh OCR runs
        // so ticking progress bars do not flicker into UNKNOWN.
        val usableObservation: LabyrinthEntryRedundancyObservation? = when {
            cached == null -> null
            sameAsCachedScene -> cached
            cached.kind == LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS &&
                cachedAtClock != Long.MIN_VALUE &&
                (now - cachedAtClock).coerceAtLeast(0L) <= downloadCarryoverGraceMillis -> cached
            else -> {
                cachedObservation = null
                cachedThumb = null
                cachedAtClock = Long.MIN_VALUE
                null
            }
        }

        val currentActionGeneration = entryActionGeneration()
        if (observedActionGeneration != currentActionGeneration) {
            if (observedActionGeneration != Long.MIN_VALUE) {
                actionGenerationChangedAt = now
            }
            observedActionGeneration = currentActionGeneration
        }

        if (!inFlight) {
            val sceneChangedSinceSubmit = lastSubmittedThumb?.let { prev ->
                meanAbsDiff(prev, currentThumb) > sceneChangeMadThreshold
            } ?: true
            val minIntervalElapsed = lastSubmittedAt == Long.MIN_VALUE ||
                (now - lastSubmittedAt).coerceAtLeast(0L) >= minIntervalMillis
            val refreshDue = lastSubmittedAt == Long.MIN_VALUE ||
                (now - lastSubmittedAt).coerceAtLeast(0L) >= refreshSameSceneMillis
            val needsPostActionRefresh = lastSubmittedActionGeneration != Long.MIN_VALUE &&
                currentActionGeneration != lastSubmittedActionGeneration &&
                actionGenerationChangedAt != Long.MIN_VALUE &&
                (now - actionGenerationChangedAt).coerceAtLeast(0L) >= postActionRefreshDelayMillis
            if ((sceneChangedSinceSubmit && minIntervalElapsed) || needsPostActionRefresh || refreshDue) {
                submitAsync(
                    bitmap = bitmap,
                    thumb = currentThumb,
                    anchorScores = result.observation.anchorScores,
                    unmatchedEventText = result.eventOcrDiagnostics?.takeIf {
                        result.observation.state == LabyrinthEntryPageState.UNKNOWN &&
                            it.status == "NO_CATALOG_MATCH" && it.reuseRejectReason == null
                    }?.rawText,
                    capturedAtMillis = capturedAtMillis,
                    submittedAtClock = now,
                    submittedActionGeneration = currentActionGeneration,
                )
            }
        }

        return result.copy(entryRedundancy = usableObservation)
    }

    private fun isInspectable(bitmap: NativeBitmap, result: LabyrinthEntryFrameResult): Boolean {
        if (bitmap.isRecycled || bitmap.width <= bitmap.height) return false
        if (result.nodeMoveConfirmation != null ||
            result.battleEndConfirmation != null ||
            result.specialEquipment?.stage != null ||
            result.shopRefreshDialog != null ||
            result.shopObservation != null
        ) {
            return false
        }
        return shouldInspect(result)
    }

    private fun submitAsync(
        bitmap: NativeBitmap,
        thumb: ByteArray,
        anchorScores: LabyrinthAnchorScores,
        unmatchedEventText: String?,
        capturedAtMillis: Long,
        submittedAtClock: Long,
        submittedActionGeneration: Long,
    ) {
        val origWidth = bitmap.width
        val origHeight = bitmap.height
        val owned = try {
            if (origWidth > maxOcrWidth) {
                val targetHeight = (origHeight.toDouble() * maxOcrWidth / origWidth)
                    .roundToInt()
                    .coerceAtLeast(1)
                NativeBitmap.createScaled(bitmap, maxOcrWidth, targetHeight, true)
            } else {
                // Always allocate an independent pixel copy: NativeBitmap.create(0,0,w,h) aliases source.
                val copy = bitmap.copyToPixelImage()
                NativeBitmap.fromOwnedPixels(copy.pixels, copy.width, copy.height)
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            AppLogger.w(LOG_TAG, "入口冗余 OCR 准备截图失败", failure)
            return
        }

        val ocrWidth = owned.width
        val ocrHeight = owned.height
        val ticketGeneration = generation
        val evidenceId = ++evidenceSequence
        inFlight = true
        lastSubmittedAt = submittedAtClock
        lastSubmittedActionGeneration = submittedActionGeneration
        lastSubmittedThumb = thumb

        try {
            submitBoxesRead(owned) { rawBoxes ->
                try {
                    val analyzed = rawBoxes?.let { boxes ->
                        val scaledBoxes = scaleBoxesToFrame(
                            boxes = boxes,
                            ocrWidth = ocrWidth,
                            ocrHeight = ocrHeight,
                            frameWidth = origWidth,
                            frameHeight = origHeight,
                        )
                        LabyrinthEntryRedundancyAnalyzer.analyze(
                            boxes = scaledBoxes,
                            frameWidth = origWidth,
                            frameHeight = origHeight,
                            anchorScores = anchorScores,
                            unmatchedEventText = unmatchedEventText,
                            capturedAtMillis = capturedAtMillis,
                            evidenceId = evidenceId,
                        )
                    }
                    synchronized(this) {
                        if (ticketGeneration == generation) {
                            inFlight = false
                            if (analyzed != null) {
                                cachedObservation = analyzed
                                cachedThumb = thumb
                                cachedAtClock = clock()
                                if (analyzed.kind != LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON) {
                                    AppLogger.d(
                                        LOG_TAG,
                                        "kind=${analyzed.kind} target=${analyzed.targetText ?: "-"} " +
                                            "label=${analyzed.label} evidenceId=${analyzed.evidenceId}",
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    if (owned !== bitmap && !owned.isRecycled) owned.recycle()
                }
            }
        } catch (failure: Exception) {
            inFlight = false
            if (owned !== bitmap && !owned.isRecycled) owned.recycle()
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            AppLogger.w(LOG_TAG, "入口冗余 OCR 提交失败", failure)
        }
    }

    internal companion object {
        private const val LOG_TAG = "EntryRedundancy"
        private const val THUMB_COLS = 24
        private const val THUMB_ROWS = 14
        const val DEFAULT_MIN_INTERVAL_MILLIS = 450L
        const val DEFAULT_REFRESH_SAME_SCENE_MILLIS = 2_000L
        const val DEFAULT_POST_ACTION_REFRESH_DELAY_MILLIS = 450L
        const val DEFAULT_SCENE_CHANGE_MAD_THRESHOLD = 10.0
        const val DEFAULT_DOWNLOAD_CARRYOVER_GRACE_MILLIS = 5_000L
        const val DEFAULT_MAX_OCR_WIDTH = 1280

        internal fun scaleBoxesToFrame(
            boxes: List<OcrRecognizedBox>,
            ocrWidth: Int,
            ocrHeight: Int,
            frameWidth: Int,
            frameHeight: Int,
        ): List<OcrRecognizedBox> {
            if (ocrWidth == frameWidth && ocrHeight == frameHeight) return boxes
            val sx = frameWidth.toDouble() / ocrWidth
            val sy = frameHeight.toDouble() / ocrHeight
            return boxes.map { box ->
                box.copy(
                    left = (box.left * sx).roundToInt().coerceIn(0, frameWidth - 1),
                    top = (box.top * sy).roundToInt().coerceIn(0, frameHeight - 1),
                    right = (box.right * sx).roundToInt().coerceIn(1, frameWidth),
                    bottom = (box.bottom * sy).roundToInt().coerceIn(1, frameHeight),
                )
            }
        }

        internal fun sampleLumaThumbnail(bitmap: NativeBitmap): ByteArray {
            val out = ByteArray(THUMB_COLS * THUMB_ROWS)
            val width = bitmap.width
            val height = bitmap.height
            var index = 0
            for (row in 0 until THUMB_ROWS) {
                val y = ((row * 2 + 1) * height) / (THUMB_ROWS * 2)
                for (col in 0 until THUMB_COLS) {
                    val x = ((col * 2 + 1) * width) / (THUMB_COLS * 2)
                    val argb = bitmap.getPixel(x.coerceIn(0, width - 1), y.coerceIn(0, height - 1))
                    val r = (argb ushr 16) and 0xff
                    val g = (argb ushr 8) and 0xff
                    val b = argb and 0xff
                    val luma = (r * 299 + g * 587 + b * 114 + 500) / 1000
                    out[index++] = luma.toByte()
                }
            }
            return out
        }

        internal fun meanAbsDiff(a: ByteArray, b: ByteArray): Double {
            if (a.size != b.size || a.isEmpty()) return Double.MAX_VALUE
            var total = 0L
            for (i in a.indices) {
                total += abs((a[i].toInt() and 0xff) - (b[i].toInt() and 0xff))
            }
            return total.toDouble() / a.size
        }
    }
}
