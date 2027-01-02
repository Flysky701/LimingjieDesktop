package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.BattleEncounterOrigin
import com.landosol.toolbox.labyrinth.kernel.planning.BattleIncomeRules
import com.landosol.toolbox.labyrinth.kernel.planning.EnhancementEffects
import com.landosol.toolbox.labyrinth.kernel.planning.OpeningEconomy
import com.landosol.toolbox.labyrinth.kernel.planning.AreaClears
import com.landosol.toolbox.labyrinth.kernel.planning.BlockClears
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreCounts
import com.landosol.toolbox.labyrinth.kernel.planning.ShopItem
import com.landosol.toolbox.labyrinth.kernel.planning.ShopItemKind
import com.landosol.toolbox.labyrinth.kernel.planning.ShopDiscountModel
import com.landosol.toolbox.labyrinth.kernel.planning.defaultEventTree
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelDecisionStatus
import com.landosol.toolbox.labyrinth.kernel.strategy.labyrinthCharacterIdToUnitId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable

@Serializable
enum class LedgerKind {
    OPENING, BALANCE, PURCHASE, REFRESH, EVENT_CHOICE, BATTLE_WIN, UNIT, RELIC,
    NODE_ENTERED, BLOCK_CLEARED, AREA_CLEARED, SHELF, END, BATTLE_PAYOUT, BATTLE_ATTEMPT,
    RESET, RETRACT, REVIVE_CONSUMED, HUD_SYNC, REFRESH_PENDING,
}

@Serializable
data class LedgerShelfItem(
    val slot: String, val kind: String, val status: String, val relicId: String?,
    val role: String?, val choiceImprint: Boolean, val rarity: Int?,
    val observedPrice: Int? = null, val characterId: String? = null,
    val choicePool: Set<String> = emptySet(), val princessFestival: Boolean = false,
)

@Serializable
enum class FailureAction { RETRY, RETRY_MULTI, REQUEST_REROLL }

/** Only catalog IDs and closed decision codes. Never serialize recommendation text or trace detail. */
@Serializable
data class ReplaySelection(
    val eligibleUnitIds: List<Int>,
    val unavailableUnitIds: List<Int>,
    val committedUnitIds: List<Int>,
    val recommendedUnitIds: List<Int>,
    val requestedFormation: LabyrinthFrontlineSurvivalMode,
    val effectiveFormation: LabyrinthFrontlineSurvivalMode?,
    val formationFallback: LabyrinthBattleFormationFallbackReason?,
    val modelStatus: BattleModelDecisionStatus?,
    val retryCount: Int,
)

internal fun LabyrinthBattleTeamRecommendation.replaySelection(
    eligible: List<String>, unavailable: Collection<String>, committed: Collection<String>,
    requested: LabyrinthFrontlineSurvivalMode, retries: Int,
): ReplaySelection? {
    fun ids(raw: Collection<String>): List<Int>? = raw.map { labyrinthCharacterIdToUnitId(it) ?: return null }
    return ReplaySelection(
        ids(eligible) ?: return null, ids(unavailable)?.sorted() ?: return null,
        ids(committed)?.sorted() ?: return null, ids(members.map { it.characterId }) ?: return null,
        requested, formationMode, formationFallbackReason, modelTrace?.status, retries,
    )
}

/** A balance anchor's reconciliationDelta is measured against the preceding projected baseline. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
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
    val shelfEdge: String? = null,
    val settledScore: Long? = null,
    val encounterKey: String? = null,
    val winningTeamIndex: Int? = null,
    val gameRemainingSec: Double? = null,
    val observedAward: Int? = null,
    val compatibleEnhancementMasks: Set<Int>? = null,
    val goldMasses: Map<Int, Double>? = null,
    /** Conditional receipt support by the four-bit five-floor enhancement mask. */
    val enhancementMinimum: Map<Int, Int>? = null,
    val enhancementMaximum: Map<Int, Int>? = null,
    val battleOrigin: BattleEncounterOrigin? = null,
    val retractedTxKeys: Set<String> = emptySet(),
    val resolvedFromTxKeys: Set<String> = emptySet(),
    val hudUnitCount: Int? = null,
    val hudRelicCount: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val selection: ReplaySelection? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val afterFailure: FailureAction? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val pendingRefresh: ShopRefreshCheckpoint? = null,
)

data class WalletEvidence(
    val confirmedAnchor: Int?, val projectedBaseline: Int?, val minBalance: Int?, val maxBalance: Int?,
    val masses: Map<Int, Double>?, val revision: Int,
    val enhancementBalances: Map<Int, IntRange> = emptyMap(),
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

    private var conditional = emptyMap<Int, IntRange>()
    private var confirmedAnchor: Int? = null
    private var minBalance: Int? = null
    private var maxBalance: Int? = null
    private var masses: Map<Int, Double>? = null

    @Synchronized
    fun walletEvidence() = WalletEvidence(confirmedAnchor, balanceBaseline, minBalance, maxBalance, masses, book.size, conditional)

    @Synchronized
    fun onOpening(guildId: Int, nodes: Set<Int>?, now: Long, observedTotal: Int? = null) {
        if ("opening" in book) {
            if (observedTotal != null && book.values.none { it.kind == LedgerKind.BALANCE || it.goldDelta != null })
                onShopCoinsObserved(observedTotal, true, now, txKey = "opening:confirmed")
            return
        }
        val byMask = OpeningEconomy.alternatives(nodes).associate { OpeningEconomy.mask(it) to OpeningEconomy.from(guildId, it, openingTotal = observedTotal).gold }
        val totals = byMask.values
        commit(LedgerEntry("opening", LedgerKind.OPENING, now, estimated = observedTotal == null,
            balanceAfter = totals.max(), uncertain = totals.min() != totals.max(),
            minGoldDelta = totals.min(), maxGoldDelta = totals.max(), enhancementMinimum = byMask, enhancementMaximum = byMask))
    }

    @get:Synchronized
    var lastUpdatedAtMillis: Long = Long.MIN_VALUE
        private set

    private fun clearDerivedState() {
        conditional = emptyMap()
        confirmedAnchor = null
        minBalance = null
        maxBalance = null
        masses = null
        lastShelf = null
        anchorBlockId = null
        balanceBaseline = null
        uncertainBalance = false
        walletAnchored = false
        lastUpdatedAtMillis = Long.MIN_VALUE
    }

    @Synchronized
    fun reset(emitJournalMarker: Boolean = false, now: Long = System.currentTimeMillis()) {
        book.clear()
        clearDerivedState()
        if (emitJournalMarker) onEntry(LedgerEntry("reset:$now", LedgerKind.RESET, now))
    }

    private fun replayBook() {
        val snapshot = book.values.toList()
        book.clear()
        clearDerivedState()
        for (entry in snapshot) {
            val committed = applyEntry(entry)
            book[entry.txKey] = committed
            if (committed.kind == LedgerKind.SHELF) lastShelf = committed
        }
    }

    private fun revise(entry: LedgerEntry): Boolean {
        book[entry.txKey] = entry
        replayBook()
        onEntry(book.getValue(entry.txKey))
        return true
    }

    @Synchronized
    fun recordFailureAction(txKey: String, action: FailureAction) {
        val attempt = book[txKey] ?: return
        if (attempt.kind != LedgerKind.BATTLE_ATTEMPT || attempt.outcome !in setOf("1", "2") ||
            attempt.afterFailure != null) return
        // Metadata only. Preserve the receipt's position and all economic projections.
        val updated = attempt.copy(afterFailure = action)
        book[txKey] = updated
        onEntry(updated)
    }

    @Synchronized
    fun recordEnd(txKey: String, outcome: String?, now: Long, score: Long?,
                  finalUnits: Int? = null, finalRelics: Int? = null): Boolean {
        val prior = book[txKey] ?: return commit(LedgerEntry(txKey, LedgerKind.END, now, outcome = outcome,
            settledScore = score, hudUnitCount = finalUnits, hudRelicCount = finalRelics))
        if (prior.kind != LedgerKind.END) return false
        val updated = prior.copy(outcome = outcome ?: prior.outcome, settledScore = score ?: prior.settledScore,
            hudUnitCount = finalUnits ?: prior.hudUnitCount, hudRelicCount = finalRelics ?: prior.hudRelicCount)
        return updated != prior && revise(updated.copy(timestampMillis = now))
    }

    @Synchronized
    fun supplementEndScore(txKey: String, score: Long): Boolean {
        val end = book[txKey]?.takeIf { it.kind == LedgerKind.END && it.settledScore != score } ?: return false
        return revise(end.copy(settledScore = score))
    }

    private fun applyEntry(entry: LedgerEntry): LedgerEntry {
        val anchor = entry.kind == LedgerKind.BALANCE || entry.kind == LedgerKind.OPENING
        val reconciliation = if (anchor) balanceBaseline?.let { base -> entry.balanceAfter?.minus(base) } else null
        if (anchor) {
            val known = entry.balanceAfter
            conditional = if (entry.kind == LedgerKind.OPENING && entry.enhancementMinimum != null) {
                entry.enhancementMinimum.mapValues { (mask, min) -> min..requireNotNull(entry.enhancementMaximum)[mask]!! }
            } else if (known != null) {
                val possible = conditional.filterValues { known in it }.keys.ifEmpty { conditional.keys }
                possible.associateWith { known..known }
            } else emptyMap()
            balanceBaseline = entry.balanceAfter
            uncertainBalance = entry.uncertain
            minBalance = entry.minGoldDelta ?: entry.balanceAfter
            maxBalance = entry.maxGoldDelta ?: entry.balanceAfter
            masses = entry.balanceAfter?.takeUnless { entry.uncertain }?.let { mapOf(it to 1.0) }
            if (!entry.estimated) confirmedAnchor = entry.balanceAfter
            uncertainBalance = uncertainBalance || entry.estimated
            walletAnchored = !entry.estimated
            anchorBlockId = entry.blockId
        } else if (entry.goldDelta != null || entry.uncertain) {
            // A purchase can spend an unresolved reward. Keep the signed projection so the next
            // anchor reconciles the whole missing payout, even if the projection falls below zero.
            val lo = entry.minGoldDelta ?: entry.goldDelta
            val hi = entry.maxGoldDelta ?: entry.goldDelta
            conditional = conditional.mapValues { (mask, r) ->
                val lower = entry.enhancementMinimum?.get(mask) ?: lo
                val upper = entry.enhancementMaximum?.get(mask) ?: hi
                (lower?.let { (r.first + it).coerceAtLeast(0) } ?: 0)..(r.last + (upper ?: 0)).coerceAtLeast(0)
            }
            minBalance = minBalance?.let { if (lo == null) 0 else (it + lo).coerceAtLeast(0) }
            maxBalance = maxBalance?.let { (it + (hi ?: 0)).coerceAtLeast(0) }
            val deltas = entry.goldMasses ?: lo?.takeIf { it == hi }?.let { mapOf(it to 1.0) }
            masses = masses?.let { before -> deltas?.let {
                val after = mutableMapOf<Int, Double>()
                for ((balance, mass) in before) for ((delta, p) in deltas) {
                    val next = balance + delta
                    if (next >= 0) after[next] = after.getOrDefault(next, 0.0) + mass * p
                }
                val total = after.values.sum()
                after.takeIf { total > 0 }?.mapValues { (_, mass) -> mass / total }
            } }
            balanceBaseline = balanceBaseline?.plus(entry.goldDelta ?: 0)
            uncertainBalance = uncertainBalance || entry.uncertain || (balanceBaseline ?: 0) < 0
            walletAnchored = false
        }
        entry.compatibleEnhancementMasks?.let { masks ->
            conditional = conditional.filterKeys(masks::contains).ifEmpty { conditional }
        }
        if (conditional.isNotEmpty()) {
            minBalance = conditional.values.minOf { it.first }
            maxBalance = conditional.values.maxOf { it.last }
        }
        if (entry.kind == LedgerKind.BATTLE_PAYOUT && minBalance != null && minBalance == maxBalance &&
            confirmedAnchor != null && balanceBaseline == minBalance) {
            uncertainBalance = false
            masses = mapOf(requireNotNull(minBalance) to 1.0)
        }
        if (anchor || entry.goldDelta != null || entry.uncertain) lastUpdatedAtMillis = entry.timestampMillis
        return entry.copy(balanceAfter = balanceBaseline, reconciliationDelta = reconciliation, balanceUncertain = uncertainBalance)
    }

    @Synchronized
    fun commit(entry: LedgerEntry): Boolean {
        when (entry.kind) {
            LedgerKind.RESET -> {
                book.clear()
                clearDerivedState()
                onEntry(entry)
                return true
            }
            LedgerKind.RETRACT -> {
                if (!book.keys.removeAll(entry.retractedTxKeys)) return false
                replayBook()
                onEntry(entry)
                return true
            }
            else -> Unit
        }
        // A pending refresh has no wallet effect. Replace it atomically under the same
        // key on first debit evidence or final settlement, never replace a settled debit.
        book[entry.txKey]?.let { prior ->
            if (prior.kind != LedgerKind.REFRESH_PENDING || prior.blockId != entry.blockId) return false
            if (entry.kind == LedgerKind.REFRESH_PENDING) {
                val old = prior.pendingRefresh ?: return false
                val next = entry.pendingRefresh ?: return false
                if (next == old || old.copy(
                        paidSeen = old.paidSeen || next.paidSeen,
                        confirmedAt = old.confirmedAt ?: next.confirmedAt,
                        conflictingFee = old.conflictingFee ?: next.conflictingFee,
                        unexpectedDebit = old.unexpectedDebit ?: next.unexpectedDebit,
                    ) != next) return false
            } else if (entry.kind != LedgerKind.REFRESH) return false
        }
        val committed = applyEntry(entry)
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

    /**
     * Records a confirmed top-right α-coin balance from the map HUD and, when the preceding
     * confirmed anchor brackets a single map NORMAL/EX battle win, returns the inferred battle
     * remaining seconds (`0..90s`) for automatic ceiling calibration.
     */
    @Synchronized
    fun onMapCoinsObserved(
        coins: Int,
        timestampMillis: Long,
        blockId: Long?,
        enhanceNodeIds: Set<Int>?,
        relicIds: Collection<Int>,
    ): Double? {
        if (coins < 0 || timestampMillis < lastUpdatedAtMillis) return null
        val inferred = inferSingleBattleRemainingSeconds(coins, enhanceNodeIds, relicIds)
        onShopCoinsObserved(
            coins = coins,
            confirmed = true,
            timestampMillis = timestampMillis,
            blockId = blockId,
            txKey = "map-ocr:${blockId ?: "map"}:$coins:$timestampMillis",
        )
        return inferred
    }

    private fun inferSingleBattleRemainingSeconds(
        coinsAfter: Int,
        enhanceNodeIds: Set<Int>?,
        relicIds: Collection<Int>,
    ): Double? {
        if (enhanceNodeIds == null) return null
        val ordered = book.values.toList()
        val anchorIdx = ordered.indexOfLast {
            (it.kind == LedgerKind.BALANCE || it.kind == LedgerKind.OPENING) && !it.estimated && it.balanceAfter != null
        }
        if (anchorIdx < 0) return null
        val previousBalance = ordered[anchorIdx].balanceAfter ?: return null
        val between = ordered.subList(anchorIdx + 1, ordered.size)
        if (between.any {
            it.kind == LedgerKind.PURCHASE || it.kind == LedgerKind.REFRESH ||
                it.kind == LedgerKind.EVENT_CHOICE || it.kind == LedgerKind.OPENING
        }) return null
        val battleWins = between.filter { it.kind == LedgerKind.BATTLE_WIN }
        if (battleWins.size != 1) return null
        val win = battleWins.single()
        val isMapOrigin = when (win.battleOrigin) {
            BattleEncounterOrigin.MAP -> true
            BattleEncounterOrigin.EVENT -> false
            null -> win.choiceId == null && ":event:" !in win.txKey && win.encounterKey?.contains(":event:") != true
        }
        if (!isMapOrigin || win.observedAward != null) return null
        val kind = win.battleKind ?: return null
        return BattleIncomeRules.inferRemainingSecondsFromGold(
            kind = kind,
            observedDelta = coinsAfter - previousBalance,
            effects = EnhancementEffects(enhanceNodeIds, relicIds),
        )
    }

    /**
     * Calibrates the ledger's unit and relic totals against confirmed map-HUD bottom-left counters.
     * Monotonic within a single run so transient OCR glitches cannot drop counts backwards.
     */
    @Synchronized
    fun onMapHudCountsObserved(
        unitCount: Int?,
        relicCount: Int?,
        timestampMillis: Long,
        blockId: Long?,
    ): Boolean {
        val prevHudUnit = book.values.mapNotNull { it.takeIf { e -> e.kind == LedgerKind.HUD_SYNC }?.hudUnitCount }.maxOrNull()
        val prevHudRelic = book.values.mapNotNull { it.takeIf { e -> e.kind == LedgerKind.HUD_SYNC }?.hudRelicCount }.maxOrNull()
        val validUnit = unitCount?.takeIf { it in 1..99 && (prevHudUnit == null || it >= prevHudUnit) }
        val validRelic = relicCount?.takeIf { it in 0..99 && (prevHudRelic == null || it >= prevHudRelic) }
        if (validUnit == null && validRelic == null) return false
        val current = confirmedCounts()
        val unitChanged = validUnit != null && (validUnit != current.units || prevHudUnit == null || validUnit > prevHudUnit)
        val relicChanged = validRelic != null && (validRelic != current.relics || prevHudRelic == null || validRelic > prevHudRelic)
        if (!unitChanged && !relicChanged) return false
        val key = "hud:${blockId ?: "map"}:${validUnit ?: "_"}:${validRelic ?: "_"}:$timestampMillis"
        return commit(
            LedgerEntry(
                txKey = key,
                kind = LedgerKind.HUD_SYNC,
                timestampMillis = timestampMillis,
                blockId = blockId,
                hudUnitCount = validUnit,
                hudRelicCount = validRelic,
            ),
        )
    }

    @Synchronized
    fun onShelfObserved(items: List<LedgerShelfItem>, blockId: Long?, refreshIndex: Int, timestampMillis: Long, edge: String? = null) {
        val visit = "$blockId:$refreshIndex"
        if (lastShelf?.let { it.txKey.startsWith("shelf:$visit:") && it.shelf == items && it.shelfEdge == edge } == true) return
        val txKey = "shelf:$visit:$timestampMillis" + if (edge == "full") ":full" else ""
        val entry = LedgerEntry(txKey, LedgerKind.SHELF, timestampMillis, blockId, shelf = items, shelfEdge = edge)
        if (commit(entry)) lastShelf = entry
    }

    /** Only the completed scan establishes stock, including rows between the viewport edges. */
    @Synchronized
    fun observedShelf(block: Long, refresh: Int): List<ShopItem>? {
        val stock = book.values.toList().asReversed().asSequence()
            .filter { it.blockId == block }
            .takeWhile { it.kind != LedgerKind.REFRESH && it.kind != LedgerKind.PURCHASE }
            .firstOrNull { it.kind == LedgerKind.SHELF && it.shelfEdge == "full" &&
                it.txKey.startsWith("shelf:$block:$refresh:") }?.shelf ?: return null
        return planningShelf(stock)
    }

    @Synchronized
    fun initialShopShelf(block: Long): List<ShopItem>? = book.values.asSequence()
        .filter { it.kind == LedgerKind.SHELF && it.blockId == block && it.shelfEdge == "full" &&
            it.txKey.startsWith("shelf:$block:0:") }
        .mapNotNull { planningShelf(it.shelf) }.firstOrNull { it.isNotEmpty() }

    private fun planningShelf(stock: List<LedgerShelfItem>): List<ShopItem>? {
        return buildList {
            for ((slot, item) in stock.withIndex()) {
                if (item.status == "DISABLED") continue
                if (item.status != "AVAILABLE") return null
                val imprint = item.kind == "ROLE_IMPRINT" && (item.role != null || item.characterId != null || item.choicePool.isNotEmpty())
                val relicId = item.relicId?.toIntOrNull()
                val price = estimatedShopItemPrice(item.rarity, imprint, item.choiceImprint, false, false,
                    item.princessFestival, relicId) ?: return null
                val kind = when {
                    imprint -> if (item.choiceImprint) ShopItemKind.ROLE_CHOICE_IMPRINT else ShopItemKind.ROLE_IMPRINT
                    relicId == null -> return null
                    relicId in CAPSTONE_RELIC_IDS -> ShopItemKind.RELIC_4STAR
                    else -> when (item.rarity) {
                        1 -> ShopItemKind.RELIC_1STAR
                        2 -> ShopItemKind.RELIC_2STAR
                        3 -> ShopItemKind.RELIC_3STAR
                        4 -> ShopItemKind.RELIC_4STAR
                        else -> return null
                    }
                }
                add(ShopItem("slot:$slot", kind, price, relicId = relicId,
                    characterId = item.characterId, choicePool = item.choicePool, observedPrice = item.observedPrice))
            }
        }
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

    fun onEstimatedPurchase(rarity: Int?, imprint: Boolean, choice: Boolean?, nodes: Set<Int>?, relic40003: Boolean,
                            now: Long, txKey: String, itemId: String?, blockId: Long?, princessFestival: Boolean? = false,
                            relicId: Int? = itemId?.toIntOrNull()?.takeUnless { imprint }) {
        val rarities = if (imprint) listOf(rarity) else rarity?.let(::listOf) ?: listOf(1, 2, 3)
        val choices = if (!imprint) listOf(false) else choice?.let(::listOf) ?: listOf(false, true)
        val prices = OpeningEconomy.alternatives(nodes).flatMap { ids ->
            rarities.flatMap { r ->
                val festivals = if (imprint && princessFestival == null) listOf(false, true) else listOf(princessFestival == true)
                choices.flatMap { choiceImprint -> festivals.mapNotNull { festival ->
                    estimatedShopItemPrice(r, imprint, choiceImprint, 21 in ids, relic40003, festival, relicId)
                        ?.let { price -> OpeningEconomy.mask(ids) to -price }
                } }
            }
        }.groupBy({ it.first }, { it.second })
        val lo = prices.values.flatten().minOrNull()
        val hi = prices.values.flatten().maxOrNull()
        commit(LedgerEntry(txKey, LedgerKind.PURCHASE, now, blockId, itemId = itemId, estimated = true,
            goldDelta = lo?.takeIf { it == hi }, uncertain = lo == null || lo != hi, minGoldDelta = lo, maxGoldDelta = hi,
            enhancementMinimum = prices.mapValues { it.value.min() }, enhancementMaximum = prices.mapValues { it.value.max() }))
    }

    @Synchronized
    fun onEventChoiceCommitted(choiceId: String?, timestampMillis: Long, txKey: String = "event:$timestampMillis",
                               blockId: Long? = null, outcome: String? = null, confirmedDebit: Int? = null, observedAward: Int? = null,
                               area: Int? = null) {
        commit(eventChoiceEntry(choiceId, timestampMillis, txKey, blockId, outcome, confirmedDebit, observedAward, area))
    }

    @Synchronized
    fun reviseEventChoice(txKey: String, outcome: String, timestampMillis: Long, confirmedDebit: Int? = null,
                          observedAward: Int? = null, area: Int? = null): Boolean {
        val prior = book[txKey]?.takeIf { it.kind == LedgerKind.EVENT_CHOICE } ?: return false
        val child = outcome.startsWith("event:") && eventOptionsByChoice[prior.choiceId]?.branches?.any {
            it.nextEventId?.toString() == outcome.removePrefix("event:")
        } == true
        val priorTentative = prior.outcome in setOf("NODE_SELECTION", "ITEM_REWARD", "ITEM_REWARD_COIN")
        if (!child && !priorTentative && confirmedDebit == null && observedAward == null) return false
        if (outcome == "NODE_SELECTION" || prior.outcome?.startsWith("event:") == true && !child) return false
        if (prior.outcome == "ITEM_REWARD_RELIC" && !child && confirmedDebit == null && observedAward == null) return false
        if (prior.outcome == "NODE_SELECTION" && outcome in setOf("ITEM_REWARD", "ITEM_REWARD_COIN") &&
            confirmedDebit == null && observedAward == null) return false
        val updated = eventChoiceEntry(prior.choiceId, prior.timestampMillis, txKey, prior.blockId, outcome,
            confirmedDebit, observedAward, area ?: prior.area)
        if (updated.copy(balanceAfter = prior.balanceAfter, reconciliationDelta = prior.reconciliationDelta,
                balanceUncertain = prior.balanceUncertain) == prior) return false
        return revise(updated.copy(timestampMillis = timestampMillis))
    }

    private fun eventChoiceEntry(choiceId: String?, timestampMillis: Long, txKey: String, blockId: Long?,
                                 outcome: String?, confirmedDebit: Int?, observedAward: Int?, area: Int?): LedgerEntry {
        val id = choiceId?.trim()?.takeIf { it.isNotEmpty() }
        // Arena prize is credited with the winning battle receipt.
        val arena = id == "arena.normal" || id == "arena.extreme" || id?.toIntOrNull() in arenaPrizes
        val nextEvent = outcome?.substringAfter("event:", "")?.toIntOrNull()
        val has40009 = "relic:40009" in book
        fun acquisition(coins: Int) = if (has40009 && coins > 0) coins * 7 / 10 else coins
        val option = eventOptionsByChoice[id]
        val known = arena || option != null || id in eventRanges || id in DETERMINISTIC_GOLD_EVENT_DELTAS
        val observedDelta = option?.let {
            val branch = when {
                outcome == "ITEM_REWARD_RELIC" -> it.branches.singleOrNull { b -> b.newRelics > 0 }
                outcome == "ITEM_REWARD_COIN" -> if (it.branches.any { b -> b.nextEventId != null }) {
                    it.branches.singleOrNull { b -> b.nextEventId == null }
                } else {
                    it.branches.singleOrNull { b -> b.newRelics == 0 && b.newUnits == 0 && b.goldDelta != 0 }
                }
                outcome == "CHARACTER_JOINED" -> it.branches.singleOrNull { b -> b.newUnits > 0 }
                nextEvent != null -> it.branches.singleOrNull { b -> b.nextEventId == nextEvent }
                outcome == "NODE_SELECTION" && it.branches.any { b -> b.nextEventId != null } ->
                    it.branches.singleOrNull { b -> b.nextEventId == null }
                else -> null
            }
            branch?.let { b -> acquisition(b.goldDelta) - it.conditionValue }
        }
        val possibilities = option?.branches?.groupBy { acquisition(it.goldDelta) - option.conditionValue }
            ?.mapValues { (_, branches) -> branches.sumOf { it.probability } }
            ?: if (id?.toIntOrNull() in 11101..11103) mapOf(acquisition(1000) to 2.0 / 3, acquisition(3000) to 1.0 / 3) else null
        val range = when {
            arena -> null
            possibilities != null -> possibilities.keys.min()..possibilities.keys.max()
            !known -> when (area) {
                1 -> 0..acquisition(500)
                2 -> -2000..acquisition(2000)
                3 -> -2000..acquisition(3000)
                else -> -4000..(if (has40009) 3800 else 8000)
            }
            else -> eventRanges[id]?.let { acquisition(it.first)..acquisition(it.last) }
        }
        val paidSlate = id == "11071" || id == "11072"
        val unresolvedDebit = paidSlate && confirmedDebit == null
        val delta = when {
            paidSlate -> confirmedDebit?.let { (observedAward ?: 0) - it }
            observedAward != null -> observedAward - (confirmedDebit ?: option?.conditionValue ?: 0)
            else -> observedDelta ?: DETERMINISTIC_GOLD_EVENT_DELTAS[id]?.let(::acquisition) ?: range?.first?.takeIf { it == range.last }
        }
        return LedgerEntry(txKey, LedgerKind.EVENT_CHOICE, timestampMillis, blockId, area = area, choiceId = id, outcome = outcome,
            goldDelta = delta, minGoldDelta = delta ?: range?.first, maxGoldDelta = if (unresolvedDebit) 0 else delta ?: range?.last,
            goldMasses = possibilities?.takeIf { delta == null && !unresolvedDebit && !arena },
            uncertain = unresolvedDebit || (range != null && delta == null) || !known)
    }

    @Synchronized
    fun encounterKey(blockId: Long, eventInstance: String? = null, encounterOrdinal: Int = 1): String {
        val instance = eventInstance ?: book.values.lastOrNull { it.blockId == blockId && it.kind == LedgerKind.EVENT_CHOICE }?.txKey
        return when {
            instance != null -> "win:$blockId:event:$instance:$encounterOrdinal"
            encounterOrdinal == 1 -> "win:$blockId" // Also the key in pre-ordinal journals.
            else -> "win:$blockId:map:$encounterOrdinal"
        }
    }

    @Synchronized
    fun onBattleWon(blockId: Long, area: Int, kind: LabyrinthCombatKind, timestampMillis: Long,
                    observedGold: Int? = null, enhanceNodeIds: Set<Int>? = null, relicIds: Set<Int> = emptySet(),
                    gameRemainingSec: Double? = null, winningTeamIndex: Int? = null,
                    eventInstance: String? = null, encounterOrdinal: Int = 1,
                    isFinalBoss: Boolean = area == 5) {
        val choice = eventInstance?.let(book::get)?.takeIf { it.blockId == blockId && it.kind == LedgerKind.EVENT_CHOICE }
            ?: book.values.lastOrNull { it.blockId == blockId && it.kind == LedgerKind.EVENT_CHOICE }
        val instance = eventInstance ?: choice?.txKey
        val key = encounterKey(blockId, instance, encounterOrdinal)
        val prizes = when (choice?.choiceId) {
            "arena.normal", "arena.extreme" -> {
                val variant = if (choice.choiceId == "arena.normal") 1 else 2
                val floorFamily = if (area in 1..5) arenaFamilies[(area - 1).coerceIn(0, arenaFamilies.lastIndex)] else null
                if (floorFamily != null) listOf(arenaPrizes.getValue(floorFamily * 10 + variant))
                else arenaPrizes.filterKeys { it % 10 == variant }.values
            }
            else -> listOfNotNull(choice?.choiceId?.toIntOrNull()?.let(arenaPrizes::get))
        }.map { if (40009 in relicIds || "relic:40009" in book) it * 7 / 10 else it }
        val origin = if (instance == null) BattleEncounterOrigin.MAP else BattleEncounterOrigin.EVENT
        val prior = book[key]
        val corrections = if (prior == null) emptyList() else book.values.filter { it.encounterKey == key && it.kind == LedgerKind.BATTLE_PAYOUT }
        val teamIndex = winningTeamIndex ?: corrections.lastOrNull { it.winningTeamIndex != null }?.winningTeamIndex ?: prior?.winningTeamIndex
        val remaining = gameRemainingSec ?: corrections.lastOrNull { it.gameRemainingSec != null }?.gameRemainingSec ?: prior?.gameRemainingSec
        val owned = if ("relic:40009" in book) relicIds + 40009 else relicIds
        fun payout(nodes: Set<Int>, timer: Double, team: Int, upper: Boolean = false) = BattleIncomeRules.goldOnWin(kind,
            teamIndex ?: team, remaining ?: timer, isFinalBoss, EnhancementEffects(nodes, owned), origin,
            if (upper) prizes.maxOrNull() else prizes.minOrNull())
        val alternatives = OpeningEconomy.alternatives(enhanceNodeIds)
        val low = observedGold ?: alternatives.mapNotNull { payout(it, 0.0, 3) }.minOrNull()
        val high = observedGold ?: alternatives.mapNotNull { payout(it, 90.0, 1, upper = true) }.maxOrNull()
        val delta = observedGold ?: payout(alternatives.first(), 30.0, 1)
        fun limits(timer: Double, team: Int, upper: Boolean = false) = alternatives.mapNotNull { ids ->
            (observedGold ?: payout(ids, timer, team, upper))?.let { OpeningEconomy.mask(ids) to it }
        }.toMap()
        val compatible = observedGold?.let { actual ->
            alternatives.filter { ids ->
                val min = payout(ids, 0.0, 3)
                val max = payout(ids, 90.0, 1, upper = true)
                min == null || max == null || actual in min..max
            }.mapTo(mutableSetOf(), OpeningEconomy::mask)
        }
        val minimum = limits(0.0, 3)
        val maximum = limits(90.0, 1, upper = true)
        if (prior != null) {
            if (!prior.estimated || corrections.any { !it.estimated } || low == null || high == null) return
            if (observedGold == null && gameRemainingSec == null && winningTeamIndex == null) return
            val refinement = if (observedGold != null) "payout:$key" else "timer:$key:$teamIndex:$remaining"
            if (refinement in book) return
            val anchored = book.values.dropWhile { it.txKey != key }.any { it.kind == LedgerKind.BALANCE }
            val receipts = listOf(prior) + corrections
            val oldDelta = receipts.sumOf { it.goldDelta ?: 0 }
            val oldLow = receipts.sumOf { it.minGoldDelta ?: it.goldDelta ?: 0 }
            val oldHigh = receipts.sumOf { it.maxGoldDelta ?: it.goldDelta ?: 0 }
            if (observedGold == null && teamIndex == prior.winningTeamIndex && remaining == prior.gameRemainingSec &&
                low == oldLow && high == oldHigh && (delta ?: low) == oldDelta) return
            commit(LedgerEntry(refinement, LedgerKind.BATTLE_PAYOUT, timestampMillis, blockId, area,
                encounterKey = key, winningTeamIndex = teamIndex, gameRemainingSec = remaining, observedAward = observedGold,
                compatibleEnhancementMasks = compatible,
                goldDelta = if (anchored) 0 else (delta ?: low) - oldDelta, estimated = observedGold == null,
                minGoldDelta = if (anchored) 0 else low - oldLow, maxGoldDelta = if (anchored) 0 else high - oldHigh,
                enhancementMinimum = minimum.mapValues { (mask, amount) -> if (anchored) 0 else amount -
                    receipts.sumOf { it.enhancementMinimum?.get(mask) ?: it.minGoldDelta ?: it.goldDelta ?: 0 } },
                enhancementMaximum = maximum.mapValues { (mask, amount) -> if (anchored) 0 else amount -
                    receipts.sumOf { it.enhancementMaximum?.get(mask) ?: it.maxGoldDelta ?: it.goldDelta ?: 0 } }))
            return
        }
        commit(LedgerEntry(key, LedgerKind.BATTLE_WIN, timestampMillis, blockId, area,
            choiceId = choice?.choiceId, battleKind = kind, battleOrigin = origin, encounterKey = key, goldDelta = delta,
            winningTeamIndex = teamIndex, gameRemainingSec = remaining, observedAward = observedGold,
            compatibleEnhancementMasks = compatible, estimated = observedGold == null, uncertain = low == null || low != high,
            minGoldDelta = low, maxGoldDelta = high,
            enhancementMinimum = minimum, enhancementMaximum = maximum))
    }

    @Synchronized
    fun onAssetsConfirmed(units: Collection<String>, relics: Collection<String>, timestampMillis: Long,
                          blockId: Long?, initial: Boolean = false,
                          reconcileShopPlaceholders: Boolean = true): Boolean {
        var added = false
        for (unit in units.map(::canonicalLabyrinthRoleId)) {
            if (commit(LedgerEntry("unit:$unit", LedgerKind.UNIT, timestampMillis, blockId, itemId = unit, initial = initial))) {
                added = true
            }
        }
        for (relic in relics) {
            val key = "relic:$relic"
            if (key in book) continue
            val pendingShop = if (!initial && reconcileShopPlaceholders) {
                book.values.firstOrNull {
                    it.kind == LedgerKind.RELIC && it.itemId == null && it.blockId == blockId &&
                        isUnidentifiedShopRelicKey(it.txKey)
                }
            } else null
            if (pendingShop != null) {
                if (resolveAsset(pendingShop.txKey, LedgerKind.RELIC, relic, timestampMillis, blockId)) {
                    added = true
                }
            } else if (commit(LedgerEntry(key, LedgerKind.RELIC, timestampMillis, blockId, itemId = relic, initial = initial))) {
                added = true
            }
        }
        return added
    }

    fun onUnidentifiedRelicAcquired(txKey: String, timestampMillis: Long, blockId: Long?) =
        unidentified(txKey, LedgerKind.RELIC, timestampMillis, blockId)

    fun onUnidentifiedUnitAcquired(txKey: String, timestampMillis: Long, blockId: Long?) =
        unidentified(txKey, LedgerKind.UNIT, timestampMillis, blockId)

    @Synchronized
    private fun unidentified(key: String, kind: LedgerKind, now: Long, block: Long?) =
        book.values.none { key in it.resolvedFromTxKeys } && commit(LedgerEntry(key, kind, now, block))

    fun resolveUnidentifiedRelic(unidentifiedTxKey: String, relicId: String, timestampMillis: Long, blockId: Long?) =
        resolveAsset(unidentifiedTxKey, LedgerKind.RELIC, relicId, timestampMillis, blockId)

    /**
     * Records a shop relic identified on its purchase completion frame. Reconciles ONLY against its
     * own exact purchase receipt placeholder, never stealing an earlier unidentified shop purchase
     * placeholder on the same [blockId].
     */
    @Synchronized
    fun onShopRelicConfirmed(
        unidentifiedTxKey: String,
        relicId: String,
        timestampMillis: Long,
        blockId: Long?,
    ): Boolean = resolveAsset(unidentifiedTxKey, LedgerKind.RELIC, relicId, timestampMillis, blockId) ||
        onAssetsConfirmed(
            emptyList(),
            listOf(relicId),
            timestampMillis,
            blockId,
            initial = false,
            reconcileShopPlaceholders = false,
        )

    fun resolveUnidentifiedUnit(unidentifiedTxKey: String, unitId: String, timestampMillis: Long, blockId: Long?) =
        resolveAsset(unidentifiedTxKey, LedgerKind.UNIT, canonicalLabyrinthRoleId(unitId), timestampMillis, blockId)

    @Synchronized
    private fun resolveAsset(key: String, kind: LedgerKind, id: String, now: Long, block: Long?): Boolean {
        val unknown = book[key]?.takeIf { it.itemId == null && it.kind == kind && it.blockId == block } ?: return false
        book.remove(key)
        val newKey = "${kind.name.lowercase()}:$id"
        val known = book[newKey]
        val identified = known?.copy(resolvedFromTxKeys = known.resolvedFromTxKeys + key)
            ?: applyEntry(unknown.copy(txKey = newKey, itemId = id, timestampMillis = minOf(unknown.timestampMillis, now), resolvedFromTxKeys = setOf(key)))
        book[newKey] = identified
        emitRetraction(block, now, setOf(key))
        onEntry(identified)
        return true
    }

    fun onReviveConsumed(encounterKey: String, timestampMillis: Long, blockId: Long?, area: Int?) =
        commit(LedgerEntry("revive:$encounterKey", LedgerKind.REVIVE_CONSUMED, timestampMillis, blockId, area, encounterKey = encounterKey))

    @Synchronized
    fun reviveConsumed() = book.values.any { it.kind == LedgerKind.REVIVE_CONSUMED }

    @Synchronized
    fun openingRandomRelicObserved(): Boolean? {
        val initialRelics = book.values.filter { it.initial && it.kind == LedgerKind.RELIC }
        if (initialRelics.isEmpty()) return null
        return initialRelics.any { it.itemId?.toIntOrNull() in 10_000..19_999 }
    }

    @Synchronized
    fun onBlockCleared(blockId: Long, area: Int, blockType: Int, areaEnd: Boolean, timestampMillis: Long): Boolean {
        if (!LabyrinthNodeTypes.isClickable(blockType)) return false
        val firstClear = commit(LedgerEntry("clear:$blockId", LedgerKind.BLOCK_CLEARED, timestampMillis, blockId, area, blockType))
        if (areaEnd) commit(LedgerEntry("area:$area", LedgerKind.AREA_CLEARED, timestampMillis, blockId, area))
        return firstClear
    }

    /** Retracts optimistic entry/clear/battle records when cursor rollback proves a node was never reached. */
    @Synchronized
    fun rollbackUnplayedBlock(blockId: Long, reattributeRewardsToBlockId: Long? = null): Boolean {
        val affected = book.values.filter { it.blockId == blockId }
        val removed = affected.filter { it.kind in setOf(LedgerKind.NODE_ENTERED, LedgerKind.BLOCK_CLEARED,
            LedgerKind.AREA_CLEARED, LedgerKind.BATTLE_WIN, LedgerKind.BATTLE_PAYOUT, LedgerKind.BATTLE_ATTEMPT,
            LedgerKind.EVENT_CHOICE, LedgerKind.PURCHASE, LedgerKind.REFRESH, LedgerKind.SHELF, LedgerKind.REVIVE_CONSUMED) }
            .mapTo(linkedSetOf()) { it.txKey }
        val moved = affected.filter { reattributeRewardsToBlockId != null &&
            it.kind in setOf(LedgerKind.UNIT, LedgerKind.RELIC) }
        if (removed.isEmpty() && moved.isEmpty()) return false
        removed.forEach(book::remove)
        moved.forEach { book[it.txKey] = it.copy(blockId = reattributeRewardsToBlockId) }
        replayBook()
        if (removed.isNotEmpty()) emitRetraction(blockId, System.currentTimeMillis(), removed)
        moved.forEach { onEntry(book.getValue(it.txKey)) }
        return true
    }

    private fun emitRetraction(block: Long?, now: Long, keys: Set<String>) =
        onEntry(LedgerEntry("retract:$block:$now", LedgerKind.RETRACT, now, blockId = block, retractedTxKeys = keys))

    fun confirmedCounts(): ScoreCounts {
        val all = entries
        val eventBlocks = all.filter { it.kind == LedgerKind.NODE_ENTERED && it.blockType == LabyrinthNodeTypes.EVENT }
            .mapNotNull { it.blockId }.toSet()
        val wins = all.filter { it.kind == LedgerKind.BATTLE_WIN && when (it.battleOrigin) {
            BattleEncounterOrigin.MAP -> true
            BattleEncounterOrigin.EVENT -> false
            null -> it.blockId !in eventBlocks && it.choiceId == null && ":event:" !in it.txKey &&
                it.encounterKey?.contains(":event:") != true
        } }
        val lastUnitHudIdx = all.indexOfLast { it.kind == LedgerKind.HUD_SYNC && it.hudUnitCount != null }
        val lastRelicHudIdx = all.indexOfLast { it.kind == LedgerKind.HUD_SYNC && it.hudRelicCount != null }
        val unitTotal = if (lastUnitHudIdx < 0) {
            all.count { it.kind == LedgerKind.UNIT }
        } else {
            val hud = all[lastUnitHudIdx]
            hud.hudUnitCount!! + all.withIndex().count { (idx, entry) ->
                idx > lastUnitHudIdx && entry.kind == LedgerKind.UNIT && entry.timestampMillis >= hud.timestampMillis
            }
        }
        val relicTotal = if (lastRelicHudIdx < 0) {
            all.count { it.kind == LedgerKind.RELIC }
        } else {
            val hud = all[lastRelicHudIdx]
            hud.hudRelicCount!! + all.withIndex().count { (idx, entry) ->
                idx > lastRelicHudIdx && entry.kind == LedgerKind.RELIC && entry.timestampMillis >= hud.timestampMillis
            }
        }
        return ScoreCounts(
            areasCleared = AreaClears.Ids(all.filter { it.kind == LedgerKind.AREA_CLEARED }.mapNotNull { it.area }.toSet()),
            blocksCleared = BlockClears.AreaIds(all.filter { it.kind == LedgerKind.BLOCK_CLEARED }.mapNotNull { it.area }),
            units = unitTotal, relics = relicTotal,
            normalWins = wins.count { it.battleKind == LabyrinthCombatKind.NORMAL },
            exWins = wins.count { it.battleKind == LabyrinthCombatKind.EX },
            bossWins = wins.count { it.battleKind == LabyrinthCombatKind.BOSS },
        )
    }

    companion object {
        private const val UNIDENTIFIED_SHOP_RELIC_PREFIX = "relic:unidentified:purchase:"
        private val CAPSTONE_RELIC_IDS = setOf(31006, 32006, 33006, 34006, 35006)

        private fun isUnidentifiedShopRelicKey(txKey: String): Boolean =
            txKey.startsWith(UNIDENTIFIED_SHOP_RELIC_PREFIX) || txKey.startsWith("relic:unidentified:shop:")

        private val DETERMINISTIC_GOLD_EVENT_DELTAS: Map<String, Int> = mapOf(
            "11011" to 200, "11012" to 200,
            "11021" to 200, "11022" to 200,
            "11031" to 200, "11032" to 200,
            "11041" to 200, "11042" to 200,
            "11081" to 0, "11082" to 1000,
            "11111" to 2000, "11112" to 0,
            "11121" to 2000, "11122" to 0,
            "11071" to -2000,
            "11072" to -2000,
        )

        private val eventOptions = defaultEventTree()
        private val eventOptionsByChoice = eventOptions.values.flatten().associateBy { it.choiceId.toString() }
        private val arenaFamilies = listOf(1105, 1109, 1113, 1117)
        private val arenaPrizes = arenaFamilies.flatMap { eventOptions.getValue(it) }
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
            princessFestival: Boolean = false,
            relicId: Int? = null,
        ): Int? {
            val basePrice = when {
                isRoleImprint && princessFestival -> if (isChoiceImprint) 3600 else 1800
                isRoleImprint -> if (isChoiceImprint) 2800 else 1200
                relicId != null && relicId in CAPSTONE_RELIC_IDS -> 9999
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
