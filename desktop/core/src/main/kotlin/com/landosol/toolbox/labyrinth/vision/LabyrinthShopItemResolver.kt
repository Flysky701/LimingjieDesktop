package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.vision.NativeBitmap

/** Every visible title is classified before a relic match can authorize a purchase. */
class LabyrinthShopItemResolver(
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readSingleLineAsync,
    private val clock: () -> Long = MonotonicClock::elapsedRealtime,
) {
    constructor(submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit) :
        this(submitTextRead, MonotonicClock::elapsedRealtime)

    private var lastTitleStartedAt = Long.MIN_VALUE
    private val ocr = RelicRoiOcr({ bitmap, done ->
        lastTitleStartedAt = clock()
        submitTextRead(bitmap, done)
    }, maximumAttempts = 2, clock = clock)
    private val categories = LabyrinthShopCategoryResolution()
    private val accepted = mutableMapOf<String, Pair<Long, RelicOcrScheduler.Read>>()
    private data class ButtonRead(val fingerprint: Long, val position: Int?, val capturedAt: Long)
    private val unknownButtons = mutableMapOf<String, ButtonRead>()

    @Synchronized
    fun clear() {
        ocr.clear()
        categories.clear()
        accepted.clear()
        unknownButtons.clear()
        lastTitleStartedAt = Long.MIN_VALUE
    }

    @Synchronized
    fun resolve(bitmap: NativeBitmap, result: LabyrinthEntryFrameResult, capturedAt: Long = clock()): LabyrinthEntryFrameResult {
        if (result.observation.state != LabyrinthEntryPageState.SHOP) {
            clear()
            return result
        }
        val shop = result.shopObservation ?: return result
        val items = shop.items.map { item ->
            item.skipOcrIfButtonUnknown()?.let { unknown ->
                accepted.remove(item.slotId)
                categories.resetSlot(item.slotId)
                if (item.visibility != LabyrinthShopItemVisibility.FULL || !shop.layoutReady || shop.visualFingerprint == 0L) {
                    unknownButtons.remove(item.slotId)
                    return@map unknown
                }
                val first = unknownButtons[item.slotId]?.takeIf {
                    it.fingerprint == shop.visualFingerprint && it.position == shop.viewport?.position
                } ?: ButtonRead(shop.visualFingerprint, shop.viewport?.position, capturedAt).also { unknownButtons[item.slotId] = it }
                return@map if (capturedAt - first.capturedAt >= BUTTON_RECHECK_MILLIS)
                    unknown.copy(status = LabyrinthShopItemStatus.UNCONFIRMED) else unknown
            }
            unknownButtons.remove(item.slotId)
            if (item.status == LabyrinthShopItemStatus.DISABLED) {
                accepted.remove(item.slotId)
                categories.resetSlot(item.slotId)
                return@map item
            }
            // Real frames carry the localized pixel crop. Original fixed rectangles remain a mock/legacy fallback.
            val titleRect = item.titleRect ?: TITLE_RECTS[item.slotId]?.let { referenceRect ->
                ReferenceFitMapper.map(bitmap.width, bitmap.height, STANDARD_REFERENCE, referenceRect)
            } ?: return@map item.copy(categoryState = LabyrinthShopCategoryState.READING)
            val fingerprint = relicRoiFingerprint(bitmap, titleRect)
            val acceptedRead = accepted[item.slotId]?.takeIf { it.first == fingerprint }?.second
            if (acceptedRead != null) {
                // A nameless read enters this cache only after its label grace window expires.
                val settled = categories.resolve(item, acceptedRead.text, acceptedRead.id, 0)
                if (settled.categoryState == LabyrinthShopCategoryState.READY) return@map settled
                accepted.remove(item.slotId)
            }
            val now = clock()
            val titleAttempt = categories.attempt(item.slotId, fingerprint, now)
            val variant = minOf(titleAttempt, 2)
            val rect = if (variant == 2) titleRect.copy(
                top = maxOf(0, titleRect.top - 3),
                height = minOf(bitmap.height - maxOf(0, titleRect.top - 3), titleRect.height + 6),
            ) else titleRect
            val ocrFingerprint = if (rect == titleRect) fingerprint else relicRoiFingerprint(bitmap, rect)
            val attempt = if (variant == 2) categories.noteVariantChurn(item.slotId, ocrFingerprint, now) else titleAttempt
            if (categories.isJitterExhausted(item.slotId, now)) {
                return@map categories.resolve(item, null, null, attempt)
            }
            // One logical slot owns all three variants. A crop switch invalidates its old ticket.
            val ocrSlot = "shop-title-${item.slotId}"
            val variantFingerprint = ocrFingerprint * 31 + variant
            val read = if (attempt >= LabyrinthShopCategoryResolution.MAX_ATTEMPTS) categories.exhaustedRead(item.slotId)
                else ocr.read(bitmap, ocrSlot, rect, scale = if (variant == 0) 2 else 3, fingerprint = variantFingerprint)
            val resolved = categories.resolve(item, read?.text, read?.id, attempt)
            val labelPending = categories.needsRoleName(resolved) &&
                categories.labelGraceOpen(item.slotId, now)
            if (resolved.categoryState == LabyrinthShopCategoryState.READY && read?.text != null && !labelPending) {
                accepted[item.slotId] = fingerprint to read
                categories.resetSlot(item.slotId)
            } else {
                val variantDone = read?.text != null || ocr.isExhaustedWithoutRead(ocrSlot, variantFingerprint)
                categories.noteVariantOutcome(
                    slot = item.slotId,
                    fingerprint = fingerprint,
                    variant = variant,
                    completed = variantDone,
                    engineLastCompletedAt = ocr.lastCompletionAt(),
                    now = now,
                    engineLastStartedAt = lastTitleStartedAt,
                    read = read,
                )
            }
            if (labelPending) resolved.copy(imprintLabelPending = true) else resolved
        }
        return result.copy(shopObservation = shop.copy(items = items))
    }

    private companion object {
        const val BUTTON_RECHECK_MILLIS = 500L
        val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)
        val TITLE_RECTS = mapOf(
            "shop_item_1" to EntryReferenceRect(125, 230, 390, 55),
            "shop_item_2" to EntryReferenceRect(703, 230, 390, 55),
            "shop_item_3" to EntryReferenceRect(1278, 230, 390, 55),
            "shop_item_4" to EntryReferenceRect(125, 513, 390, 55),
            "shop_item_5" to EntryReferenceRect(703, 513, 390, 55),
            "shop_item_6" to EntryReferenceRect(1278, 513, 390, 55),
        )
    }
}
