package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.AreaClears
import com.landosol.toolbox.labyrinth.kernel.planning.BlockClears
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreCounts
import com.landosol.toolbox.labyrinth.kernel.planning.ShopDiscountModel
import com.landosol.toolbox.labyrinth.kernel.planning.defaultEventTree
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import kotlinx.serialization.Serializable

@Serializable
enum class LedgerKind {
    OPENING, BALANCE, PURCHASE, REFRESH, EVENT_CHOICE, BATTLE_WIN, UNIT, RELIC,
    NODE_ENTERED, BLOCK_CLEARED, AREA_CLEARED, SHELF, END,
}

@Serializable
data class LedgerShelfItem(
    val slot: String, val kind: String, val status: String, val relicId: String?,
    val role: String?, val choiceImprint: Boolean, val rarity: Int?,
)

/** A balance anchor's reconciliationDelta is measured against the preceding projected baseline. */
@Serializable
data class LedgerEntry(
    val txKey: String,
    val kind: LedgerKind,
    val timestampMillis: Long,
    val blockId: Long? = null,
    val area: Int? = null,
    val blockType: Int? = null,
    val fromBlockId: Long? = null,
    val itemId: String? = null,
    val choiceId: String? = null,
    val outcome: String? = null,
    val battleKind: LabyrinthCombatKind? = null,
    val goldDelta: Int? = null,
    val estimated: Boolean = false,
    val uncertain: Boolean = false,
    val minGoldDelta: Int? = null,
    val maxGoldDelta: Int? = null,
    val balanceAfter: Int? = null,
    val reconciliationDelta: Int? = null,
    val balanceUncertain: Boolean = false,
    val initial: Boolean = false,
    val shelf: List<LedgerShelfItem> = emptyList(),
    val settledScore: Long? = null,
)

/** One transaction book per run. Unresolved payouts retain their baseline for the next OCR anchor. */
class LabyrinthAlphaRupeeLedger(private val onEntry: (LedgerEntry) -> Unit = {}) {
    private val book = linkedMapOf<String, LedgerEntry>()
    val entries: List<LedgerEntry> @Synchronized get() = book.values.toList()
    @get:Synchronized
    var balanceBaseline: Int? = null
        private set
    private var uncertainBalance = false
    private var walletAnchored = false
    private var anchorBlockId: Long? = null
    private var lastShelf: LedgerEntry? = null
    val currentBalance: Int? @Synchronized get() = balanceBaseline.takeUnless { uncertainBalance }

    @get:Synchronized
    var lastUpdatedAtMillis: Long = Long.MIN_VALUE
        private set

    @Synchronized
    fun reset() {
        book.clear()
        lastShelf = null
        anchorBlockId = null
        balanceBaseline = null
        uncertainBalance = false
        walletAnchored = false
        lastUpdatedAtMillis = Long.MIN_VALUE
    }

    @Synchronized
    fun commit(entry: LedgerEntry): Boolean {
        if (entry.txKey in book) return false
        val anchor = entry.kind == LedgerKind.BALANCE || entry.kind == LedgerKind.OPENING
        val reconciliation = if (anchor) balanceBaseline?.let { base -> entry.balanceAfter?.minus(base) } else null
        if (anchor) {
            balanceBaseline = entry.balanceAfter
            uncertainBalance = false
            walletAnchored = entry.kind == LedgerKind.BALANCE
            anchorBlockId = entry.blockId
        } else if (entry.goldDelta != null || entry.uncertain) {
            // A purchase can spend an unresolved reward. Keep the signed projection so the next
            // anchor reconciles the whole missing payout, even if the projection falls below zero.
            balanceBaseline = balanceBaseline?.plus(entry.goldDelta ?: 0)
            uncertainBalance = uncertainBalance || entry.uncertain || (balanceBaseline ?: 0) < 0
            walletAnchored = false
        }
        if (anchor || entry.goldDelta != null || entry.uncertain) lastUpdatedAtMillis = entry.timestampMillis
        val committed = entry.copy(balanceAfter = balanceBaseline, reconciliationDelta = reconciliation, balanceUncertain = uncertainBalance)
        book[entry.txKey] = committed
        onEntry(committed)
        return true
    }

    @Synchronized
    fun onShopCoinsObserved(coins: Int?, confirmed: Boolean, timestampMillis: Long,
                            blockId: Long? = null, txKey: String = "ocr:$blockId:$timestampMillis") {
        if (!confirmed || coins == null || coins < 0 || timestampMillis < lastUpdatedAtMillis) return
        if (walletAnchored && blockId == anchorBlockId && coins == balanceBaseline) return
        commit(LedgerEntry(txKey, LedgerKind.BALANCE, timestampMillis, blockId, balanceAfter = coins))
    }

    @Synchronized
    fun onShelfObserved(items: List<LedgerShelfItem>, blockId: Long?, refreshIndex: Int, timestampMillis: Long) {
        val visit = "$blockId:$refreshIndex"
        if (lastShelf?.let { it.txKey.startsWith("shelf:$visit:") && it.shelf == items } == true) return
        val entry = LedgerEntry("shelf:$visit:$timestampMillis", LedgerKind.SHELF, timestampMillis, blockId, shelf = items)
        if (commit(entry)) lastShelf = entry
    }

    @Synchronized
    fun onShopRefreshCommitted(fee: Int, observedCoinsAfter: Int?, timestampMillis: Long,
                               txKey: String = "refresh:$timestampMillis", blockId: Long? = null) {
        val debit = LedgerEntry(txKey, LedgerKind.REFRESH, timestampMillis, blockId, goldDelta = -fee.coerceAtLeast(0))
        if (!commit(debit)) return
        onShopCoinsObserved(observedCoinsAfter, true, timestampMillis, blockId, "$txKey:balance")
    }

    fun onShopPurchaseCommitted(itemPrice: Int?, timestampMillis: Long, txKey: String = "purchase:$timestampMillis",
                                itemId: String? = null, blockId: Long? = null) {
        val price = itemPrice?.takeIf { it >= 0 }
        commit(LedgerEntry(txKey, LedgerKind.PURCHASE, timestampMillis, blockId, itemId = itemId,
            goldDelta = price?.let { -it }, estimated = price != null, uncertain = price == null))
    }

    fun onEventChoiceCommitted(choiceId: String?, timestampMillis: Long, txKey: String = "event:$timestampMillis",
                               blockId: Long? = null, outcome: String? = null) {
        val id = choiceId?.trim()
        // Arena prize is credited with the winning battle receipt.
        val arena = id?.toIntOrNull() in arenaPrizes
        val nextEvent = outcome?.substringAfter("event:", "")?.toIntOrNull()
        val observedDelta = eventOptionsByChoice[id]?.takeIf { nextEvent != null }?.let { option ->
            option.branches.singleOrNull { it.nextEventId == nextEvent }?.let { it.goldDelta - option.conditionValue }
        }
        val range = if (arena) null else eventRanges[id]
        val delta = observedDelta ?: DETERMINISTIC_GOLD_EVENT_DELTAS[id] ?: range?.first?.takeIf { it == range.last }
        commit(LedgerEntry(txKey, LedgerKind.EVENT_CHOICE, timestampMillis, blockId, choiceId = id, outcome = outcome,
            goldDelta = delta, minGoldDelta = range?.first, maxGoldDelta = range?.last,
            uncertain = (range != null && delta == null) || id == null))
    }

    @Synchronized
    fun onBattleWon(blockId: Long, area: Int, kind: LabyrinthCombatKind, timestampMillis: Long, observedGold: Int? = null) {
        if ("win:$blockId" in book) return
        val choice = book.values.lastOrNull { it.blockId == blockId && it.kind == LedgerKind.EVENT_CHOICE }?.choiceId
        val prize = choice?.toIntOrNull()?.let { arenaPrizes[it] }
        // The map planning model supplies estimates until the shop wallet confirms the reward.
        val delta = observedGold ?: prize ?: when (kind) {
            LabyrinthCombatKind.NORMAL -> 300
            LabyrinthCombatKind.EX -> 500
            LabyrinthCombatKind.BOSS -> if (area == 5) 0 else 600
        }
        commit(LedgerEntry("win:$blockId", LedgerKind.BATTLE_WIN, timestampMillis, blockId, area,
            choiceId = choice, battleKind = kind, goldDelta = delta, estimated = observedGold == null && prize == null))
    }

    fun onAssetsConfirmed(units: Collection<String>, relics: Collection<String>, timestampMillis: Long,
                          blockId: Long?, initial: Boolean = false) {
        for (unit in units.map(::canonicalLabyrinthRoleId)) {
            commit(LedgerEntry("unit:$unit", LedgerKind.UNIT, timestampMillis, blockId, itemId = unit, initial = initial))
        }
        for (relic in relics) {
            commit(LedgerEntry("relic:$relic", LedgerKind.RELIC, timestampMillis, blockId, itemId = relic, initial = initial))
        }
    }

    fun onBlockCleared(blockId: Long, area: Int, blockType: Int, areaEnd: Boolean, timestampMillis: Long) {
        if (LabyrinthNodeTypes.isClickable(blockType)) {
            commit(LedgerEntry("clear:$blockId", LedgerKind.BLOCK_CLEARED, timestampMillis, blockId, area, blockType))
            if (areaEnd) commit(LedgerEntry("area:$area", LedgerKind.AREA_CLEARED, timestampMillis, blockId, area))
        }
    }

    fun confirmedCounts(): ScoreCounts {
        val all = entries
        return ScoreCounts(
            areasCleared = AreaClears.Ids(all.filter { it.kind == LedgerKind.AREA_CLEARED }.mapNotNull { it.area }.toSet()),
            blocksCleared = BlockClears.AreaIds(all.filter { it.kind == LedgerKind.BLOCK_CLEARED }.mapNotNull { it.area }),
            units = all.count { it.kind == LedgerKind.UNIT }, relics = all.count { it.kind == LedgerKind.RELIC },
            normalWins = all.count { it.battleKind == LabyrinthCombatKind.NORMAL && it.kind == LedgerKind.BATTLE_WIN },
            exWins = all.count { it.battleKind == LabyrinthCombatKind.EX && it.kind == LedgerKind.BATTLE_WIN },
            bossWins = all.count { it.battleKind == LabyrinthCombatKind.BOSS && it.kind == LedgerKind.BATTLE_WIN },
        )
    }

    companion object {
        private val DETERMINISTIC_GOLD_EVENT_DELTAS: Map<String, Int> = mapOf(
            "11011" to 200, "11012" to 200,
            "11021" to 200, "11022" to 200,
            "11031" to 200, "11032" to 200,
            "11041" to 200, "11042" to 200,
            "11082" to 1000,
            "11111" to 2000,
            "11121" to 2000,
            "11071" to -2000,
            "11072" to -2000,
        )

        private val eventOptions = defaultEventTree()
        private val eventOptionsByChoice = eventOptions.values.flatten().associateBy { it.choiceId.toString() }
        private val arenaPrizes = listOf(1105, 1109, 1113, 1117).flatMap { eventOptions.getValue(it) }
            .associate { it.choiceId to it.branches.first().goldDelta }
        private val eventRanges = buildMap {
            for (option in eventOptions.values.flatten()) {
                val deltas = option.branches.map { it.goldDelta - option.conditionValue }
                put(option.choiceId.toString(), deltas.min()..deltas.max())
            }
            for (id in 11101..11103) put(id.toString(), 1000..3000)
        }

        fun estimatedShopItemPrice(
            rarity: Int?,
            isRoleImprint: Boolean,
            isChoiceImprint: Boolean,
            enhanceNode21: Boolean,
            hasRelic40003: Boolean,
        ): Int? {
            val basePrice = when {
                isRoleImprint -> if (isChoiceImprint) 2800 else 1200
                rarity == 1 -> 1800
                rarity == 2 -> 2800
                rarity == 3 -> 3800
                rarity == 4 -> 9999
                else -> return null
            }
            return ShopDiscountModel(enhanceNode21, hasRelic40003).price(basePrice)
        }
    }
}
