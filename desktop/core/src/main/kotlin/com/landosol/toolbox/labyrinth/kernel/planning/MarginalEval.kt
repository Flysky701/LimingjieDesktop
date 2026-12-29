package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueSource
import com.landosol.toolbox.labyrinth.kernel.strategy.labyrinthCharacterIdToUnitId
import kotlin.math.abs

data class BattleExam(
    val questId: Int,
    val area: Int,
    val isBoss: Boolean,
    val weight: Double = 1.0,
    val maxTeams: Int = 3,
    val isEx: Boolean = false,
    val expectedTimeSec: Double = 0.0,
    val limitSeconds: Double = 90.0,
    val origin: BattleEncounterOrigin = BattleEncounterOrigin.MAP,
    val isFinalBoss: Boolean = false,
    val eventAward: Int? = null,
    val blockId: Long? = null,
    val eventInstance: String? = null,
    val immediateAssets: Boolean = true,
    val sequential: Boolean = false,
) {
    companion object {
        const val UNRECOGNIZED_QUEST = 0
    }

    internal val kind get() = when {
        isBoss -> LabyrinthCombatKind.BOSS
        isEx -> LabyrinthCombatKind.EX
        else -> LabyrinthCombatKind.NORMAL
    }
}

data class ShopVisitState(val blockId: Long, val refreshesUsed: Int = 0, val shelf: List<ShopItem>? = null,
                          val initialShelf: List<ShopItem>? = null)

internal val HEADCOUNT_RELIC_IDS = setOf(50001, 50010)

internal fun Set<String>.canonicalRoleIds(): Set<String> =
    if (isEmpty()) emptySet() else mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId)

data class PlanningState(
    val difficulty: Int,
    val currentArea: Int,
    val ownedCharacterIds: Set<String>,
    val relicIds: Set<Int>,
    val markStacks: Map<LabyrinthRelicMark, Int>,
    val remainingShops: Int,
    val enhanceNode21: Boolean,
    val reviveAvailable: Boolean,
    val alphaRupee: Int? = null,
    val targetScore: Long = 0L,
    val confirmedPts: Long = 0L,
    val scoreRemainder: Int = 0,
    val enhanceNodeIds: Set<Int>? = null,
    val walletEvidence: com.landosol.toolbox.labyrinth.WalletEvidence? = null,
    val cursorBlockId: Long? = null,
    val openShop: ShopVisitState? = null,
    val pendingEventId: Int? = null,
    val reviveUsed: Int = 0,
    val guildId: Int = 0,
    val confirmedAreaIds: Set<Int> = emptySet(),
    val checkCancelled: (() -> Unit)? = null,
    val remainingPolicy: com.landosol.toolbox.labyrinth.LabyrinthRoutePolicy? = null,
    val openingRandomRelicObserved: Boolean? = null,
    val concreteAssets: Boolean = true,
    val blockedCharacterIds: Set<String> = emptySet(),
) {
    val blockedPolicyActive get() = blockedCharacterIds.isNotEmpty()
    val canonicalBlockedCharacterIds = blockedCharacterIds.canonicalRoleIds()
    val blockedPolicyFingerprint get() = canonicalBlockedCharacterIds.joinToString(",")
    val combatOwnedCharacterIds get() = ownedCharacterIds.canonicalRoleIds() - canonicalBlockedCharacterIds
    internal val discount: ShopDiscountModel get() = ShopDiscountModel(enhanceNodeIds?.contains(21) ?: enhanceNode21, 40003 in relicIds)
}

enum class BattleOutcomeResult { WIN, TIMEOUT, WIPE }

data class BattleOutcome(
    val probability: Double,
    val result: BattleOutcomeResult,
    val teamsActuallyUsed: Int,
    val winningTeamIndex: Int?,
    val winRemRatio: Double?,
    val gameRemainingSec: Double?,
    val goldEstimate: Int?,
    val realElapsedSec: Double,
)

data class PassEstimate(
    val pPass: Double,
    val expectedTeams: Double,
    val teamWinProbs: List<Double> = emptyList(),
    val selectedTeams: List<List<Int>> = emptyList(),
    val source: BattleValueSource? = null,
    val firstTeamKillProb: Double = teamWinProbs.firstOrNull() ?: pPass,
    val predictedWinRemRatio: Double? = null,
    val predictedWinRemRatioStd: Double? = null,
    val outcomes: List<BattleOutcome> = emptyList(),
    val expectedGold: Double = 0.0,
    val expectedRealTimeSec: Double = 0.0,
    val selectionReason: String? = null,
    val retryOverheadSec: Double = 0.0,
)

fun interface BattlePassEstimator {
    val supportsUnknownNormal: Boolean get() = false
    fun estimate(state: PlanningState, exam: BattleExam): PassEstimate?
}

interface SeedAwareBattlePassEstimator : BattlePassEstimator {
    fun estimate(state: PlanningState, exam: BattleExam, seedTeams: List<List<Int>>): PassEstimate?
    override fun estimate(state: PlanningState, exam: BattleExam): PassEstimate? =
        estimate(state, exam, emptyList())
}

data class BattlePassProfile(
    val conditionalPassProbs: List<Double>,
    val pPass: Double,
    val expectedTeams: Double,
    val expectedTimeSec: Double = 0.0,
    val selectedTeamsByQuest: Map<Int, List<List<Int>>> = emptyMap(),
    val usedModel: Boolean = false,
)

/** The revive charge survives a win and can retry one non-boss exam across the whole sequence. */
fun passProfile(
    state: PlanningState,
    exams: List<BattleExam>,
    estimator: BattlePassEstimator?,
    seedTeamsByQuest: Map<Int, List<List<Int>>> = emptyMap(),
): BattlePassProfile? {
    var withCharge = if (state.reviveAvailable) 1.0 else 0.0
    var withoutCharge = 1.0 - withCharge
    var expectedTeams = 0.0
    var expectedTimeSec = 0.0
    val selectedTeamsByQuest = linkedMapOf<Int, List<List<Int>>>()
    var usedModel = false
    val conditional = exams.map { exam ->
        checkPlanningCancellation(state.checkCancelled)
        val knownQuest = exam.questId != BattleExam.UNRECOGNIZED_QUEST
        val canEstimate = exam.immediateAssets && (knownQuest || exam.kind == LabyrinthCombatKind.NORMAL && estimator?.supportsUnknownNormal == true)
        val modeled = if (canEstimate) when (estimator) {
            is SeedAwareBattlePassEstimator -> estimator.estimate(state, exam, seedTeamsByQuest[exam.questId].orEmpty())
            else -> estimator?.estimate(state, exam)
        } else null
        if (modeled == null && canEstimate && knownQuest) return null
        val estimate = modeled ?: PassEstimate(if (exam.isBoss) 0.99 else if (exam.isEx) 0.98 else 0.995, 1.0)
        if (modeled != null) usedModel = true
        if (estimate.selectedTeams.isNotEmpty()) {
            selectedTeamsByQuest[exam.questId] = estimate.selectedTeams
        }
        val p = estimate.pPass
        require(p in 0.0..1.0)
        val alive = withCharge + withoutCharge
        val retry = if (exam.isBoss) 0.0 else withCharge * (1.0 - p)
        expectedTeams += (alive + retry) * estimate.expectedTeams
        val modeledTime = estimate.outcomes.isNotEmpty() && estimate.expectedRealTimeSec > 0.0
        val attemptTime = if (modeledTime) estimate.expectedRealTimeSec else exam.expectedTimeSec
        expectedTimeSec += (alive + retry) * attemptTime
        if (modeledTime) expectedTimeSec += retry * estimate.retryOverheadSec
        withCharge *= p
        withoutCharge = (withoutCharge + retry) * p
        if (alive > 0.0) (withCharge + withoutCharge) / alive else 0.0
    }
    return BattlePassProfile(conditional, withCharge + withoutCharge, expectedTeams, expectedTimeSec, selectedTeamsByQuest, usedModel)
}

private fun seedTeamsWithAddedCharacters(
    beforeSeeds: Map<Int, List<List<Int>>>,
    addedCharacterIds: Iterable<String>,
): Map<Int, List<List<Int>>> {
    val addedUnits = addedCharacterIds.mapNotNull(::labyrinthCharacterIdToUnitId).distinct()
    if (beforeSeeds.isEmpty() || addedUnits.isEmpty()) return beforeSeeds
    return beforeSeeds.mapValues { (_, teams) ->
        val swaps = addedUnits.flatMap { addedUnitId ->
            teams.take(1).flatMap { team ->
                if (addedUnitId in team) emptyList()
                else team.indices.map { slot -> team.toMutableList().apply { set(slot, addedUnitId) }.sorted() }
            }
        }
        (teams + swaps).distinct()
    }
}

fun battleValue(
    state: PlanningState,
    exams: List<BattleExam>,
    estimator: BattlePassEstimator?,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
): Double = passProfile(state, exams, estimator)?.let { battlePoints(exams, it, settings, state.difficulty) } ?: 0.0

private fun battlePoints(
    exams: List<BattleExam>,
    profile: BattlePassProfile,
    settings: ScoreSettings,
    difficulty: Int,
): Double {
    var survival = 1.0
    return exams.indices.sumOf { index ->
        val exam = exams[index]
        val pts = when {
            exam.isBoss -> bossWinDeltaPts(settings, difficulty)
            exam.isEx -> exWinDeltaPts(settings, difficulty)
            else -> normalWinDeltaPts(settings, difficulty)
        }
        val pass = profile.conditionalPassProbs[index]
        if (exam.sequential) survival *= pass
        exam.weight * pts * if (exam.sequential) survival else pass
    }
}

@kotlinx.serialization.Serializable
data class RelicMarkAward(val mark: LabyrinthRelicMark, val count: Int)

fun awardCollections(
    state: PlanningState,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    characterIds: Iterable<String> = emptyList(),
    relicIds: Iterable<Int> = emptyList(),
    newUnits: Int = 0,
    newRelics: Int = 0,
    relicMarks: Map<Int, RelicMarkAward> = emptyMap(),
): PlanningState {
    require(newUnits >= 0 && newRelics >= 0 && state.scoreRemainder in 0..99)
    val owned = state.ownedCharacterIds.mapTo(hashSetOf(), ::canonicalLabyrinthRoleId)
    val addedUnits = characterIds.map(::canonicalLabyrinthRoleId).toSet() - owned
    val addedRelics = relicIds.toSet() - state.relicIds
    val marks = state.markStacks.toMutableMap()
    for (relicId in addedRelics) {
        val (mark, count) = relicMarks[relicId] ?: continue
        if (count > 0) marks[mark] = marks.getOrDefault(mark, 0) + count
    }
    val base = (addedUnits.size.toLong() + newUnits) * settings.unitPts +
        (addedRelics.size.toLong() + newRelics) * settings.relicPts
    val ticks = state.scoreRemainder + base * settings.scoreRates.getValue(state.difficulty)
    return state.copy(
        ownedCharacterIds = owned + addedUnits,
        relicIds = state.relicIds + addedRelics,
        markStacks = marks,
        reviveAvailable = state.reviveAvailable || (state.reviveUsed == 0 && REVIVE_RELIC_ID in addedRelics),
        confirmedPts = state.confirmedPts + Math.floorDiv(ticks, 100L),
        scoreRemainder = Math.floorMod(ticks, 100L).toInt(),
    )
}

data class RoleChoiceEval(
    val characterId: String,
    val totalScore: Double,
    val battleDeltaPts: Double,
    val collectionDeltaPts: Double,
    val beforePassProb: Double,
    val afterPassProb: Double,
    val usedModel: Boolean,
    val combatDeltaPts: Double = battleDeltaPts,
    val headcountRelicDeltaPts: Double = 0.0,
    val isBlockedCandidate: Boolean = false,
)

data class RelicChoiceEval(
    val relicId: Int,
    val totalScore: Double,
    val battleDeltaPts: Double,
    val collectionDeltaPts: Double,
    val shopDiscountDeltaPts: Double,
    val markSynergyPts: Double,
    val beforePassProb: Double,
    val afterPassProb: Double,
    val usedModel: Boolean,
)

private fun Map<Long, Double>.expectedPts(): Double = entries.sumOf { (pts, p) -> pts * p }

fun evaluateRoleChoices(
    state: PlanningState,
    candidates: Iterable<String>,
    exams: List<BattleExam> = emptyList(),
    estimator: BattlePassEstimator? = null,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    shelfModel: ShopShelfModel = ShopShelfModel(),
    shopCurve: ((PlanningState) -> Double)? = null,
): List<RoleChoiceEval> {
    val before = passProfile(state, exams, estimator)
    val walletValue = shopCurve ?: PlanningWalletCurve(settings, shelfModel)::value
    val beforeShop = walletValue(state)
    val beforeSeeds = before?.selectedTeamsByQuest.orEmpty()
    val owned = state.ownedCharacterIds.canonicalRoleIds()
    return candidates.map { id ->
        val after = awardCollections(state, settings, characterIds = listOf(id))
        val canonicalId = canonicalLabyrinthRoleId(id)
        val blocked = canonicalId in state.canonicalBlockedCharacterIds
        val profile = when {
            canonicalId in owned -> before
            blocked && after.relicIds.none(HEADCOUNT_RELIC_IDS::contains) -> before
            blocked -> passProfile(after, exams, estimator, beforeSeeds)
            else -> passProfile(after, exams, estimator, seedTeamsWithAddedCharacters(beforeSeeds, listOf(canonicalId)))
        }
        val battle = if (before != null && profile != null) {
            battlePoints(exams, profile, settings, state.difficulty) - battlePoints(exams, before, settings, state.difficulty)
        } else 0.0
        val collection = (after.confirmedPts - state.confirmedPts).toDouble()
        val shop = walletValue(after) - beforeShop
        RoleChoiceEval(id, collection + shop + battle, battle, collection, before?.pPass ?: 0.0,
            profile?.pPass ?: 0.0, exams.isNotEmpty() && before?.usedModel == true && profile?.usedModel == true,
            combatDeltaPts = if (blocked) 0.0 else battle, headcountRelicDeltaPts = if (blocked) battle else 0.0,
            isBlockedCandidate = blocked)
    }.sortedWith(compareByDescending<RoleChoiceEval> { it.totalScore }.thenBy { it.characterId })
}

fun evaluateRelicChoices(
    state: PlanningState,
    candidates: Iterable<Int>,
    exams: List<BattleExam> = emptyList(),
    estimator: BattlePassEstimator? = null,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    shelfModel: ShopShelfModel = ShopShelfModel(),
    relicMarks: Map<Int, RelicMarkAward> = emptyMap(),
    shopCurve: ((PlanningState) -> Double)? = null,
): List<RelicChoiceEval> {
    val before = passProfile(state, exams, estimator)
    val walletValue = shopCurve ?: PlanningWalletCurve(settings, shelfModel)::value
    val beforeShop = walletValue(state)
    val beforeSeeds = before?.selectedTeamsByQuest.orEmpty()
    return candidates.map { id ->
        val after = awardCollections(state, settings, relicIds = listOf(id), relicMarks = relicMarks)
        val profile = if (after == state) before else passProfile(after, exams, estimator, beforeSeeds)
        var battle = 0.0
        var markSynergy = 0.0
        if (before != null && profile != null) {
            val afterPts = battlePoints(exams, profile, settings, state.difficulty)
            battle = afterPts - battlePoints(exams, before, settings, state.difficulty)
            if (after.markStacks != state.markStacks) {
                val withoutMark = passProfile(after.copy(markStacks = state.markStacks), exams, estimator, beforeSeeds)
                if (withoutMark != null) {
                    markSynergy = afterPts - battlePoints(exams, withoutMark, settings, state.difficulty)
                    battle -= markSynergy
                }
            }
        }
        val collection = (after.confirmedPts - state.confirmedPts).toDouble()
        val afterShop = walletValue(after)
        val discountDelta = if (after.discount != state.discount) {
            afterShop - walletValue(after.copy(relicIds = after.relicIds - 40003))
        } else 0.0
        RelicChoiceEval(id, collection + (afterShop - beforeShop) + battle + markSynergy, battle, collection,
            discountDelta, markSynergy, before?.pPass ?: 0.0, profile?.pPass ?: 0.0,
            exams.isNotEmpty() && before?.usedModel == true && profile?.usedModel == true)
    }.sortedWith(compareByDescending<RelicChoiceEval> { it.totalScore }.thenBy { it.relicId })
}

data class EventBranchSpec(
    val probability: Double = 1.0,
    val goldDelta: Int = 0,
    val nextEventId: Int? = null,
    val characterIds: List<String> = emptyList(),
    val relicIds: List<Int> = emptyList(),
    val newUnits: Int = 0,
    val newRelics: Int = 0,
    val elapsedSec: Double = 0.0,
    val battleKindWon: LabyrinthCombatKind? = null,
    val terminalWipe: Boolean = false,
    val usedRevive: Boolean = false,
    val preserveConcreteAssets: Boolean = false,
)

/** Two draws without replacement. Keep named combat candidates, then group the other
 * draws by whether they add a collection award. Multiplicity preserves the original odds. */
internal fun guildPairBranches(rankedPool: List<String>, owned: Set<String>, k: Int, gold: Int): List<EventBranchSpec> {
    if (rankedPool.size < 2) return listOf(EventBranchSpec(goldDelta = gold, characterIds = rankedPool,
        newUnits = if (rankedPool.isEmpty()) 2 else 0, preserveConcreteAssets = true))
    data class Group(val id: String?, val anonymousUnits: Int, val size: Int)
    val unowned = rankedPool.filterNot(owned::contains)
    val groups = unowned.take(k).map { Group(it, 0, 1) } +
        listOf(Group(null, 1, (unowned.size - k).coerceAtLeast(0)), Group(null, 0, rankedPool.size - unowned.size))
    val pairs = rankedPool.size.toLong() * (rankedPool.size - 1) / 2
    return buildList {
        for ((i, first) in groups.withIndex()) for (j in i until groups.size) {
            val second = groups[j]
            val weight = if (i == j) first.size.toLong() * (first.size - 1) / 2 else first.size.toLong() * second.size
            if (weight > 0) add(EventBranchSpec(weight.toDouble() / pairs, gold,
                characterIds = listOfNotNull(first.id, second.id), newUnits = first.anonymousUnits + second.anonymousUnits,
                preserveConcreteAssets = true))
        }
    }
}

data class EventOptionSpec(
    val choiceId: Int,
    val branches: List<EventBranchSpec> = listOf(EventBranchSpec()),
    val conditionValue: Int = 0,
    val timeSec: Double = 0.0,
) {
    init {
        checkProbabilityMass(branches.map(EventBranchSpec::probability))
        require(conditionValue >= 0 && timeSec.isFinite() && timeSec >= 0.0)
        require(branches.all { it.newUnits >= 0 && it.newRelics >= 0 && it.elapsedSec.isFinite() && it.elapsedSec >= 0.0 })
    }
}

/** An arena defeat consumes the available charge and retries the same fight once. */
internal fun EventOptionSpec.attempts(revive: Boolean): List<EventBranchSpec> {
    if (!revive || branches.none { it.terminalWipe }) return branches
    return branches.flatMap { first ->
        if (!first.terminalWipe) listOf(first) else branches.map { retry ->
            retry.copy(probability = first.probability * retry.probability, usedRevive = true,
                elapsedSec = first.elapsedSec + BattleTimingModel().retrySec + timeSec + retry.elapsedSec)
        }
    }
}

data class EventChoiceOutcome(
    val probability: Double,
    val state: PlanningState,
    val elapsedSec: Double,
    val choices: List<Int>,
    val branchIndices: List<Int>,
    val terminalWipe: Boolean = false,
)

data class EventChoiceEval(
    val choiceId: Int,
    val totalScore: Double,
    val collectionDeltaPts: Double,
    val shopDeltaPts: Double,
    val battleDeltaPts: Double,
    val probReachTarget: Double,
    val expectedTimeSec: Double,
    val outcomes: List<EventChoiceOutcome>,
    val usedModel: Boolean,
) {
    val nextState: PlanningState? get() = outcomes.singleOrNull()?.state
}

private fun checkProbabilityMass(probabilities: Iterable<Double>) {
    require(probabilities.all { it in 0.0..1.0 } && abs(probabilities.sum() - 1.0) <= 1e-12)
}

private val eventRanking = Comparator<EventChoiceEval> { a, b ->
    when {
        abs(a.totalScore - b.totalScore) > 1e-9 -> b.totalScore.compareTo(a.totalScore)
        abs(a.probReachTarget - b.probReachTarget) > 1e-9 -> b.probReachTarget.compareTo(a.probReachTarget)
        abs(a.expectedTimeSec - b.expectedTimeSec) > 1e-9 -> a.expectedTimeSec.compareTo(b.expectedTimeSec)
        else -> a.choiceId.compareTo(b.choiceId)
    }
}

internal fun applyEventBranch(state: PlanningState, principal: Int, branch: EventBranchSpec,
                              settings: ScoreSettings, relicMarks: Map<Int, RelicMarkAward> = emptyMap()): PlanningState {
    val gold = state.alphaRupee?.let { Math.addExact(it - principal, branch.goldDelta) }
    require(gold == null || gold >= 0) { "Event branch spends more gold than available" }
    val delta = branch.goldDelta.toLong() - principal
    val wallet = state.walletEvidence
    val shiftedWallet = if (gold == null && wallet != null && delta != 0L) {
        fun shifted(balance: Int) = (balance + delta).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val masses = wallet.masses?.entries?.groupingBy { shifted(it.key) }
            ?.fold(0.0) { total, entry -> total + entry.value }
        wallet.copy(
            minBalance = wallet.minBalance?.let(::shifted), maxBalance = wallet.maxBalance?.let(::shifted),
            masses = masses, enhancementBalances = wallet.enhancementBalances.mapValues { (_, range) ->
                shifted(range.first)..shifted(range.last)
            },
        )
    } else wallet
    val battleBase = when (branch.battleKindWon) {
        LabyrinthCombatKind.NORMAL -> settings.normalPts
        LabyrinthCombatKind.EX -> settings.exPts
        LabyrinthCombatKind.BOSS -> settings.bossPts
        null -> 0
    }
    val ticks = state.scoreRemainder + battleBase.toLong() * settings.scoreRates.getValue(state.difficulty)
    return awardCollections(state.copy(alphaRupee = gold, walletEvidence = shiftedWallet,
        concreteAssets = state.concreteAssets && (branch.preserveConcreteAssets || (branch.newUnits == 0 && branch.newRelics == 0)),
        reviveAvailable = state.reviveAvailable && !branch.usedRevive, reviveUsed = state.reviveUsed + if (branch.usedRevive) 1 else 0,
        confirmedPts = state.confirmedPts + ticks / 100, scoreRemainder = (ticks % 100).toInt()), settings, branch.characterIds,
        branch.relicIds, branch.newUnits, branch.newRelics, relicMarks)
}

private val arenaEventIds = setOf(1105, 1109, 1113, 1117)

/** Production event variants extend the unchanged cross-language reference tree. */
internal fun officialEventTree(
    normal: Double,
    ex: Double,
    guild9: Boolean,
    hasBattleGoldBonus: Boolean = false,
    battleRemainingSec: Double = 54.0,
): Map<Int, List<EventOptionSpec>> {
    val tree = defaultEventTree(normal, ex).toMutableMap()
    for (event in 1101..1104) tree[event] = (1..2).map { slot ->
        EventOptionSpec(event * 10 + slot, listOf(EventBranchSpec(goldDelta = 200, newUnits = 2)))
    }
    tree[1108] = listOf(
        EventOptionSpec(11081, listOf(EventBranchSpec(0.5, newRelics = 1), EventBranchSpec(0.5, newUnits = 2))),
        EventOptionSpec(11082, listOf(EventBranchSpec(goldDelta = 1000))),
    )
    tree[1110] = (11101..11103).map { choice ->
        EventOptionSpec(choice, listOf(EventBranchSpec(1.0 / 3, goldDelta = 3000), EventBranchSpec(2.0 / 3, goldDelta = 1000)))
    }
    tree[1111] = listOf(
        EventOptionSpec(11111, listOf(EventBranchSpec(goldDelta = 2000))),
        EventOptionSpec(11112, listOf(EventBranchSpec(newRelics = 1))),
    )
    tree[1112] = listOf(
        EventOptionSpec(11121, listOf(EventBranchSpec(goldDelta = 2000))),
        EventOptionSpec(11122, (2..4).map { EventBranchSpec(1.0 / 3, characterIds = listOf("1047"), newUnits = it) }),
    )
    val effects = EnhancementEffects(if (hasBattleGoldBonus) setOf(41) else emptySet(), if (guild9) setOf(40009) else emptySet())
    return tree.mapValues { (id, options) -> options.map { option ->
        option.copy(branches = option.branches.mapIndexed { index, branch ->
            val prize = if (guild9) branch.goldDelta * 7 / 10 else branch.goldDelta
            if (id !in arenaEventIds) branch.copy(goldDelta = prize)
            else if (index == 1) branch.copy(goldDelta = 0, terminalWipe = true)
            else {
                val kind = if (option.choiceId % 10 == 1) LabyrinthCombatKind.NORMAL else LabyrinthCombatKind.EX
                branch.copy(newUnits = 1, newRelics = if (kind == LabyrinthCombatKind.EX) 1 else 0,
                    goldDelta = requireNotNull(BattleIncomeRules.goldOnWin(kind, 1, battleRemainingSec, false, effects,
                        BattleEncounterOrigin.EVENT, prize)))
            }
        })
    } }
}

/** Resolves each continuation after observing its parent branch and checking the new wallet. */
fun evaluateEventOptions(
    state: PlanningState,
    options: List<EventOptionSpec>,
    exams: List<BattleExam> = emptyList(),
    estimator: BattlePassEstimator? = null,
    deductConditionPrincipal: Boolean = true,
    eventTree: Map<Int, List<EventOptionSpec>> = emptyMap(),
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    relicMarks: Map<Int, RelicMarkAward> = emptyMap(),
    shelfModel: ShopShelfModel = ShopShelfModel(),
    shopCurve: ((PlanningState) -> Double)? = null,
    shopDistributionFn: ((PlanningState) -> Map<Long, Double>)? = null,
    futureScoreDistribution: Map<Long, Double> = mapOf(0L to 1.0),
    targetScore: Long = state.targetScore,
    lambdaRate: Double = 0.0,
    firstContinuation: Boolean = false,
    continuation: ((PlanningState) -> RouteDpResult)? = null,
): List<EventChoiceEval> {
    require(lambdaRate.isFinite() && lambdaRate >= 0.0)
    checkProbabilityMass(futureScoreDistribution.values)

    val wallet by lazy { PlanningWalletCurve(settings, shelfModel) }
    fun payouts(s: PlanningState): Map<Long, Double>? =
        shopDistributionFn?.invoke(s)?.also { checkProbabilityMass(it.values) }
            ?: if (shopCurve == null) wallet.payouts(s) else null

    val suffixes = mutableMapOf<PlanningState, RouteDpResult>()
    val initialShop = if (continuation == null) payouts(state)?.expectedPts() ?: shopCurve?.invoke(state) ?: 0.0 else 0.0
    val initialProfile = passProfile(state, exams, estimator)
    val beforeSeeds = initialProfile?.selectedTeamsByQuest.orEmpty()
    val initialCombatRoles = state.combatOwnedCharacterIds
    fun points(profile: BattlePassProfile) = battlePoints(exams, profile, settings, state.difficulty)
    val initialBattle = initialProfile?.let(::points) ?: 0.0

    fun evaluate(choiceId: Int, outcomes: List<EventChoiceOutcome>): EventChoiceEval {
        var direct = 0.0
        var shop = 0.0
        var battle = 0.0
        var hit = 0.0
        var time = 0.0
        var usedModel = initialProfile?.usedModel == true
        val clearMass = outcomes.sumOf { if (it.terminalWipe) 0.0 else it.probability }
        for (outcome in outcomes) {
            checkPlanningCancellation(state.checkCancelled)
            val (prob, after, elapsed) = outcome
            if (outcome.terminalWipe) {
                time += prob * elapsed
                continue
            }
            val scoreWeight = if (clearMass > 0.0) prob / clearMass else 0.0
            if (continuation != null) {
                val suffix = suffixes.getOrPut(after) { continuation(after) }
                usedModel = usedModel || suffix.usedModel
                direct += scoreWeight * (after.confirmedPts - state.confirmedPts)
                shop += scoreWeight * (suffix.expectedScore - after.confirmedPts)
                hit += prob * suffix.probReachTarget
                time += prob * (elapsed + suffix.expectedTimeSec)
                continue
            }
            val distribution = payouts(after)
            val balance = distribution?.expectedPts() ?: shopCurve?.invoke(after) ?: 0.0
            val addedCombatRoles = after.combatOwnedCharacterIds - initialCombatRoles
            val onlyBlockedCollection = state.blockedPolicyActive && addedCombatRoles.isEmpty() &&
                after.relicIds.none(HEADCOUNT_RELIC_IDS::contains) &&
                after.copy(ownedCharacterIds = state.ownedCharacterIds, confirmedPts = state.confirmedPts,
                    scoreRemainder = state.scoreRemainder) == state
            val profile = if (after == state || onlyBlockedCollection) initialProfile else
                passProfile(after, exams, estimator, seedTeamsWithAddedCharacters(beforeSeeds, addedCombatRoles))
            direct += scoreWeight * (after.confirmedPts - state.confirmedPts)
            shop += scoreWeight * (balance - initialShop)
            time += prob * (elapsed + (profile?.expectedTimeSec ?: 0.0))
            if (initialProfile != null && profile != null) battle += scoreWeight * (points(profile) - initialBattle)
            usedModel = usedModel || profile?.usedModel == true
            if (targetScore > 0) {
                val pass = if (exams.isEmpty()) 1.0 else profile?.pPass
                    ?: requireNotNull(passProfile(after, exams.map { it.copy(immediateAssets = false) }, null)).pPass
                val shopHit = { pts: Double ->
                    futureScoreDistribution.entries.sumOf { (extra, p) ->
                        if (after.confirmedPts + pts + extra >= targetScore) p else 0.0
                    }
                }
                val hitGivenPass = distribution?.entries?.sumOf { (pts, p) -> p * shopHit(pts.toDouble()) }
                    ?: shopHit(balance)
                hit += prob * pass * hitGivenPass
            }
        }
        val total = direct + shop + battle
        return EventChoiceEval(choiceId, total, direct, shop, battle, hit, time, outcomes, usedModel)
    }

    fun expand(
        start: EventChoiceOutcome,
        choices: List<EventOptionSpec>,
        visiting: Set<Int>,
    ): List<EventChoiceEval> = choices.mapNotNull { option ->
        val wallet = start.state.alphaRupee
        if ((wallet ?: 0) < option.conditionValue) return@mapNotNull null
        val principal = if (deductConditionPrincipal) option.conditionValue else 0
        val outcomes = option.attempts(start.state.reviveAvailable).flatMapIndexed { index, branch ->
            checkPlanningCancellation(state.checkCancelled)
            if (branch.probability == 0.0) return@flatMapIndexed emptyList()
            val after = applyEventBranch(start.state, principal, branch, settings, relicMarks)
            val leaf = EventChoiceOutcome(branch.probability, after, start.elapsedSec + option.timeSec + branch.elapsedSec,
                start.choices + option.choiceId, start.branchIndices + index, branch.terminalWipe)
            val next = branch.nextEventId ?: return@flatMapIndexed listOf(leaf)
            require(next !in visiting) { "Cycle in event chain at $next" }
            val nextOptions = requireNotNull(eventTree[next]) { "Missing event options for $next" }
            val continuations = expand(leaf, nextOptions, visiting + next)
            val chosen = if (firstContinuation) continuations.firstOrNull() else continuations.minWithOrNull(eventRanking)
            chosen?.outcomes?.map { it.copy(probability = branch.probability * it.probability) } ?: listOf(leaf)
        }
        evaluate(option.choiceId, outcomes)
    }

    return expand(EventChoiceOutcome(1.0, state, 0.0, emptyList(), emptyList()), options, emptySet())
        .sortedWith(eventRanking)
}

/** Reference outcomes for the recorded multistage events, exchanges and coin battles. */
fun defaultEventTree(normalWinProb: Double = 1.0, exWinProb: Double = 1.0): Map<Int, List<EventOptionSpec>> = buildMap {
    val fishProbabilities = listOf(0.5, 0.25, 0.10)
    val slotPrizes = listOf(2000, 4000, 8000)
    for (family in 14..16) {
        for (stage in 1..3) {
            val eventId = stage * 1000 + 300 + family
            val choiceId = eventId * 10 + 1
            val success = if (family == 14) fishProbabilities[stage - 1] else 0.5
            val prize = if (family == 16) slotPrizes[stage - 1] else 0
            val principal = if (family == 16 && stage > 1) slotPrizes[stage - 2] else 0
            val win = EventBranchSpec(
                success, prize, nextEventId = (eventId + 1000).takeIf { stage < 3 },
                newUnits = if (family == 15 && stage == 3) 2 else 0,
                newRelics = if (family == 14) 1 else 0,
            )
            val play = EventOptionSpec(choiceId, listOf(win, EventBranchSpec(1.0 - success, 500)), principal, 1.0)
            put(eventId, if (family != 14 && stage > 1) {
                listOf(play, EventOptionSpec(choiceId + 1, listOf(EventBranchSpec(newUnits = if (family == 15) 2 else 0))))
            } else listOf(play))
        }
    }
    put(1107, listOf(
        EventOptionSpec(11071, listOf(EventBranchSpec(newRelics = 1)), conditionValue = 2000),
        EventOptionSpec(11072, listOf(EventBranchSpec(newUnits = 1)), conditionValue = 2000),
        EventOptionSpec(11073, listOf(EventBranchSpec(.5, 1500), EventBranchSpec(.5, 2000))),
    ))
    for ((eventId, coins) in mapOf(1105 to 200, 1109 to 300, 1113 to 400, 1117 to 500)) {
        put(eventId, listOf(normalWinProb to coins, exWinProb to coins * 3 / 2).mapIndexed { index, (win, prize) ->
            EventOptionSpec(eventId * 10 + index + 1, listOf(EventBranchSpec(win, prize), EventBranchSpec(1.0 - win, 500)),
                timeSec = 1.0)
        })
    }
}
