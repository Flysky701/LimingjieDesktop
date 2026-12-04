package com.landosol.toolbox.labyrinth.vision

/**
 * Current-frame visual evidence only. This identity deliberately contains neither trusted OCR
 * text nor button rectangles/actionability: retaining a calculation never authorizes a click.
 * The caller owns the previously trusted event and the unchanged semantic planning inputs.
 */
internal data class LabyrinthEventVisualIdentity(
    val sceneEpoch: Long,
    val frameWidth: Int,
    val frameHeight: Int,
    val fingerprint: String,
    val cropRect: EntryPixelRect,
    val layoutCount: Int,
    val titleFingerprint: String? = null,
) {
    companion object {
        /** Fail closed unless the diagnostic describes a complete, in-frame event layout. */
        fun from(
            sceneEpoch: Long,
            frameWidth: Int,
            frameHeight: Int,
            diagnostic: LabyrinthEventOcrDiagnostics?,
        ): LabyrinthEventVisualIdentity? {
            if (sceneEpoch < 0L || frameWidth <= 0 || frameHeight <= 0) return null
            val evidence = diagnostic ?: return null
            val fingerprint = evidence.fingerprint?.takeIf { it.isNotBlank() } ?: return null
            val crop = evidence.cropRect ?: return null
            // Long arithmetic avoids wrapping an otherwise valid EntryPixelRect's endpoints.
            if (crop.left.toLong() + crop.width > frameWidth.toLong() ||
                crop.top.toLong() + crop.height > frameHeight.toLong()
            ) return null
            val layoutCount = evidence.completeLayoutCount?.takeIf { it in 1..3 } ?: return null
            val confidences = evidence.buttonConfidencesByOptionCount[layoutCount] ?: return null
            if (confidences.size != layoutCount ||
                confidences.any { !it.isFinite() || it !in MINIMUM_LAYOUT_BUTTON_CONFIDENCE..1.0 }
            ) return null
            if (labyrinthCompleteEventLayoutCount(
                    evidence.buttonConfidencesByOptionCount, MINIMUM_LAYOUT_BUTTON_CONFIDENCE,
                ) != layoutCount
            ) return null
            return LabyrinthEventVisualIdentity(
                sceneEpoch = sceneEpoch,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                fingerprint = fingerprint,
                cropRect = crop,
                layoutCount = layoutCount,
                titleFingerprint = evidence.titleFingerprint?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/**
 * A bounded calculation-only grace period for a normal OCR cache refresh. The caller must first
 * verify the same previously trusted event and semantic calculation key, and must prohibit clicks
 * while the current event observation is absent/untrusted. No prior OCR/button evidence is reused.
 */
internal fun canRetainEventCalculationDuringOcrExpiry(
    lastTrusted: LabyrinthEventVisualIdentity?,
    current: LabyrinthEventVisualIdentity?,
    page: LabyrinthEntryPageState,
    diagnostic: LabyrinthEventOcrDiagnostics?,
): Boolean {
    if (page != LabyrinthEntryPageState.EVENT_CHOICE) return false
    val previous = lastTrusted ?: return false
    val visual = current ?: return false
    val evidence = diagnostic ?: return false
    if (evidence.status != "TITLE_WAITING_OCR" && evidence.status != "WAITING_OCR") return false
    // Validate that the supplied identity really belongs to this current diagnostic.
    if (LabyrinthEventVisualIdentity.from(
            visual.sceneEpoch, visual.frameWidth, visual.frameHeight, evidence,
        ) != visual
    ) return false
    if (previous.sceneEpoch != visual.sceneEpoch ||
        previous.frameWidth != visual.frameWidth ||
        previous.frameHeight != visual.frameHeight ||
        previous.cropRect != visual.cropRect ||
        previous.layoutCount != visual.layoutCount
    ) return false
    if (previous.titleFingerprint != null || visual.titleFingerprint != null) {
        if (!fingerprintMatchesWithin(
                previous.titleFingerprint,
                visual.titleFingerprint,
                LabyrinthEventOcrCache.MAX_TITLE_FINGERPRINT_DISTANCE,
            )
        ) return false
    }
    val maxDistance = if (evidence.status == "TITLE_WAITING_OCR") {
        LabyrinthEventOcrCache.MAX_TITLE_FINGERPRINT_DISTANCE
    } else {
        LabyrinthEventOcrCache.MAX_CROP_FINGERPRINT_DISTANCE
    }
    if (!fingerprintMatchesWithin(previous.fingerprint, visual.fingerprint, maxDistance)) return false
    val cache = evidence.cache ?: return false
    val distance = cache.fingerprintDistance ?: return false
    if (cache.status != "EXPIRED" || cache.cachedCropRect != visual.cropRect ||
        distance !in 0..maxDistance || cache.lastResultStatus != "TEXT"
    ) return false
    val age = cache.ageMillis ?: return false
    val lifetime = cache.cacheLifetimeMillis
    if (lifetime <= 0L || age < lifetime) return false
    // Both operands are now nonnegative and age >= lifetime, so subtraction cannot overflow.
    // At the exclusive upper boundary, one OCR request-timeout window has elapsed: fail closed.
    return age - lifetime < MAXIMUM_OCR_REFRESH_GRACE_MILLIS
}

internal fun isSameEventVisualDuringRefresh(
    previous: LabyrinthEventVisualIdentity?,
    current: LabyrinthEventVisualIdentity?,
): Boolean {
    if (previous == null || current == null) return false
    if (previous.sceneEpoch != current.sceneEpoch ||
        previous.frameWidth != current.frameWidth ||
        previous.frameHeight != current.frameHeight ||
        previous.cropRect != current.cropRect ||
        previous.layoutCount != current.layoutCount
    ) return false
    if (previous.titleFingerprint != null || current.titleFingerprint != null) {
        if (!fingerprintMatchesWithin(
                previous.titleFingerprint,
                current.titleFingerprint,
                LabyrinthEventOcrCache.MAX_TITLE_FINGERPRINT_DISTANCE,
            )
        ) return false
    }
    // Full animated event crops carry a distinct titleFingerprint alongside the crop dHash;
    // title-only probes set fingerprint == titleFingerprint (or omit titleFingerprint in tests).
    val isFullAnimatedCrop = previous.titleFingerprint != null &&
        previous.titleFingerprint != previous.fingerprint
    val maxDistance = if (isFullAnimatedCrop) {
        LabyrinthEventOcrCache.MAX_CROP_FINGERPRINT_DISTANCE
    } else {
        LabyrinthEventOcrCache.MAX_TITLE_FINGERPRINT_DISTANCE
    }
    return fingerprintMatchesWithin(previous.fingerprint, current.fingerprint, maxDistance)
}

private fun fingerprintMatchesWithin(first: String?, second: String?, maxDistance: Int): Boolean {
    if (first == null || second == null) return false
    if (first == second) return true
    if (maxDistance <= 0) return false
    val a = parseUnsignedHexLong(first) ?: return false
    val b = parseUnsignedHexLong(second) ?: return false
    return java.lang.Long.bitCount(a xor b) <= maxDistance
}

private fun parseUnsignedHexLong(value: String): Long? {
    if (value.isEmpty() || value.length > 16) return null
    return runCatching { java.lang.Long.parseUnsignedLong(value, 16) }.getOrNull()
}

private const val MINIMUM_LAYOUT_BUTTON_CONFIDENCE = 0.12
private const val MAXIMUM_OCR_REFRESH_GRACE_MILLIS = 5_000L
