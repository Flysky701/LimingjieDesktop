package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRouteEvaluationMode
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import kotlin.math.roundToInt

data class ReachableShop(val blockId: Long, val area: Int, val maxRefreshes: Int = 2, val refreshesUsed: Int = 0)

internal data class DownstreamShop(
    val blockId: Long,
    val area: Int,
    val incomeBefore: Int,
    val conservativeIncomeBefore: Int = incomeBefore,
    val incomePmf: Map<Int, Double> = mapOf(incomeBefore to 1.0),
)
internal data class ShopProjection(val shops: List<DownstreamShop>, val fixedTicks: Long, val reachesFinalArea: Boolean = true,
    val nonShopPmf: Map<Long, Double> = mapOf(0L to 1.0))

data class LabyrinthRunPlanningContext(
    val enabled: Boolean,
    val difficulty: Int,
    val currentArea: Int,
    val upcomingExams: List<BattleExam>,
    val remainingShops: Int,
    val enhanceNode21: Boolean,
    val reviveAvailable: Boolean,
    val observedRelicIds: Set<Int>,
    val markStacks: Map<LabyrinthRelicMark, Int>,
    val alphaRupee: Int?,
    val scoreSettings: ScoreSettings = ScoreSettings.currentOfficial(),
    val passEstimator: BattlePassEstimator?,
    var cacheFingerprint: String,
    val targetScore: Long = 0L,
    val enhanceNodeIds: Set<Int>? = null,
    val reachableShops: List<ReachableShop> = emptyList(),
    val cursorBlockId: Long? = null,
    val openShop: ShopVisitState? = null,
    val walletEvidence: com.landosol.toolbox.labyrinth.WalletEvidence? = null,
    val confirmedPts: Long = 0,
    val scoreRemainder: Int = 0,
    val eventExam: BattleExam? = null,
    val guildId: Int = 0,
    val remainingGraph: RouteGraph? = null,
    val selectedShops: List<ReachableShop> = reachableShops,
    val selectedExams: List<BattleExam> = upcomingExams,
    val confirmedBlockIds: Set<Long> = emptySet(),
    val confirmedAreaIds: Set<Int> = emptySet(),
    val reviveUsed: Int = 0,
    internal val regularShopShelfModel: ShopShelfModel? = null,
    val shopPolicy: ShopPlanningPolicy = ShopPlanningPolicy(),
    internal val maxPlanningStates: Int = DEFAULT_MAX_DP_STATES,
    internal val selectedSuccessors: Map<Long, Long> = emptyMap(),
    val openingRandomRelicObserved: Boolean? = null,
    val blockedCharacterIds: Set<String> = emptySet(),
) {
    val blockedPolicyActive get() = blockedCharacterIds.isNotEmpty()
    val canonicalBlockedCharacterIds = blockedCharacterIds.canonicalRoleIds()
    val blockedPolicyFingerprint get() = canonicalBlockedCharacterIds.joinToString(",")

    init {
        // copy() may carry the preceding policy's fingerprint or a freshly supplied live fingerprint.
        val base = if (cacheFingerprint.startsWith("blocked=")) cacheFingerprint.substringAfter('|') else cacheFingerprint
        cacheFingerprint = if (blockedPolicyActive) "blocked=$blockedPolicyFingerprint|$base" else base
    }
    /** Follow one connected suffix. A missing cursor/graph supplies no evidence of a terminal shop. */
    internal fun shopProjection(relics: Set<Int>, ownedRoles: Set<String> = emptySet()): ShopProjection? {
        val graph = remainingGraph ?: return null
        val block = openShop?.blockId ?: cursorBlockId ?: return null
        val start = graph.starts.firstOrNull { graph.nodes.getValue(it).blockId == block }
            ?: graph.order.firstOrNull { graph.nodes.getValue(it).blockId == block } ?: return null
        if (graph.nodes.getValue(start).blockType != Node.SHOP) return null
        val path = generateSequence(start) { id ->
            val children = graph.children.getValue(id)
            val selected = selectedSuccessors[graph.nodes.getValue(id).blockId]
            children.firstOrNull { graph.nodes.getValue(it).blockId == selected } ?: children.firstOrNull()
        }.toList()
        val lastShop = path.indexOfLast { graph.nodes.getValue(it).blockType == Node.SHOP }
        val shops = mutableListOf<DownstreamShop>()
        val clearedAreas = confirmedAreaIds.toMutableSet()
        val finalArea = if (difficulty == 1) 3 else 5
        val effects = EnhancementEffects(enhanceNodeIds, relics)
        val pool by lazy { UnknownEventPool(scoreSettings, 0.98, effects.hasBattleGoldBonus == true) }
        val rate = scoreSettings.scoreRates.getValue(difficulty)
        data class EventScore(val ticks: Long, val ownsJun: Boolean)
        var eventScores = mapOf(EventScore(0, "1047" in ownedRoles) to 1.0)
        var incomeDist = mapOf(0 to 1.0)
        var conservative = 0
        var base = 0L
        fun addIncomeBranches(branches: List<Pair<Int, Double>>) {
            if (branches.size == 1 && branches[0].second == 1.0) {
                val delta = branches[0].first
                if (delta != 0) incomeDist = incomeDist.mapKeys { (gold, _) -> gold + delta }
                return
            }
            val next = mutableMapOf<Int, Double>()
            for ((prior, pPrior) in incomeDist) {
                if (pPrior <= 0.0) continue
                for ((delta, pDelta) in branches) {
                    if (pDelta <= 0.0) continue
                    val total = prior + delta
                    next[total] = next.getOrDefault(total, 0.0) + pPrior * pDelta
                }
            }
            if (next.isNotEmpty()) incomeDist = next
        }
        for ((index, id) in path.withIndex()) {
            val node = graph.nodes.getValue(id)
            if (id in graph.areaEnds && clearedAreas.add(node.area)) base += scoreSettings.areaClearPts.getValue(node.area)
            if (node.blockId in confirmedBlockIds || node.blockType in listOf(Node.START, Node.CLEAR, Node.UNKNOWN)) continue
            base += scoreSettings.blockPts.getValue(node.area)
            val final = node.blockType == Node.BOSS && node.area == finalArea
            base += scoreSettings.nodeDropBase(node.blockType, final)
            val kind = when (node.blockType) {
                Node.NORMAL_BATTLE -> LabyrinthCombatKind.NORMAL
                Node.EX_BATTLE -> LabyrinthCombatKind.EX
                Node.BOSS -> LabyrinthCombatKind.BOSS
                else -> null
            }
            if (kind != null) {
                val priors = BattleIncomeRules.fallbackClearPriors(kind, final)
                addIncomeBranches(priors.map { prior ->
                    requireNotNull(BattleIncomeRules.goldOnWin(kind, prior.winningTeamIndex, prior.gameRemainingSec, final, effects)) to prior.weight
                })
                conservative += BattleIncomeRules.conservativeGoldOnWin(kind, final, effects)
                base += when (kind) {
                    LabyrinthCombatKind.NORMAL -> scoreSettings.normalPts
                    LabyrinthCombatKind.EX -> scoreSettings.exPts
                    LabyrinthCombatKind.BOSS -> scoreSettings.bossPts
                }
            } else if (node.blockType == Node.EVENT) {
                val knownArena = eventExam?.takeIf { it.blockId == node.blockId && it.origin == BattleEncounterOrigin.EVENT && it.eventAward != null }
                    ?: selectedExams.firstOrNull {
                        it.blockId == node.blockId && it.origin == BattleEncounterOrigin.EVENT && it.eventAward != null
                    }
                if (knownArena != null) {
                    val expectedGold = requireNotNull(BattleIncomeRules.goldOnWin(
                        knownArena.kind, 1, BattleIncomeRules.DEFAULT_WIN_REMAINING_SEC, knownArena.isFinalBoss,
                        effects, BattleEncounterOrigin.EVENT, knownArena.eventAward,
                    ))
                    val conservativeGold = BattleIncomeRules.conservativeGoldOnWin(
                        knownArena.kind, knownArena.isFinalBoss, effects, BattleEncounterOrigin.EVENT, knownArena.eventAward,
                    )
                    addIncomeBranches(listOf(expectedGold to 1.0))
                    conservative += conservativeGold
                    base += scoreSettings.unitPts.toLong() + if (knownArena.isEx) scoreSettings.relicPts.toLong() else 0L
                } else {
                    val expectedSoFar = incomeDist.entries.sumOf { (g, p) -> g * p }.roundToInt()
                    val wallet = (alphaRupee ?: 0) + expectedSoFar
                    val next = mutableMapOf<EventScore, Double>()
                    val eventCoinDist = mutableMapOf<Int, Double>()
                    var minEventCoins = Int.MAX_VALUE
                    for ((ownsJun, scores) in eventScores.entries.groupBy { it.key.ownsJun }) {
                        val groupWeight = scores.sumOf { it.value }
                        val outcomes = pool.clearOutcomes(node.area, effects.hasRelic40009, wallet,
                            hasFutureShop = index < lastShop, ownedRoles = if (ownsJun) setOf("1047") else emptySet())
                        for ((o, p) in outcomes) {
                            if (p <= 0.0) continue
                            eventCoinDist[o.coins] = eventCoinDist.getOrDefault(o.coins, 0.0) + groupWeight * p
                            if (o.coins < minEventCoins) minEventCoins = o.coins
                        }
                        for ((prior, weight) in scores) for ((o, p) in outcomes) {
                            if (p <= 0.0) continue
                            val score = EventScore(prior.ticks + o.base * rate, ownsJun || o.addsJun)
                            next[score] = next.getOrDefault(score, 0.0) + weight * p
                        }
                    }
                    if (eventCoinDist.isNotEmpty()) {
                        addIncomeBranches(eventCoinDist.entries.map { it.key to it.value })
                        if (minEventCoins != Int.MAX_VALUE && minEventCoins > 0) conservative += minEventCoins
                    }
                    eventScores = next
                }
            } else if (index > 0 && node.blockType == Node.SHOP) {
                val expectedIncome = incomeDist.entries.sumOf { (g, p) -> g * p }.roundToInt()
                shops += DownstreamShop(node.blockId, node.area, expectedIncome, conservative, incomeDist)
                incomeDist = mapOf(0 to 1.0)
                conservative = 0
            }
        }
        val end = path.last()
        val minimum = eventScores.keys.minOf { it.ticks }
        val pmf = eventScores.entries.groupBy { it.key.ticks - minimum }.mapValues { (_, scores) -> scores.sumOf { it.value } }
        return ShopProjection(shops, base * rate + minimum, graph.nodes.getValue(end).area == finalArea && end in graph.clearEnds, pmf)
    }

    companion object {
        internal fun assetFingerprint(roles: Set<String>, relics: Set<Int>): String =
            roles.map(::canonicalLabyrinthRoleId).distinct().sorted().joinToString(",") +
                "|" + relics.sorted().joinToString(",")

        fun fromRoute(
            enabled: Boolean,
            route: LabyrinthRouteJson?,
            allNodes: List<LabyrinthMapNode> = route?.toFullMap().orEmpty(),
            currentArea: Int?,
            observedRelicIds: Set<Int>,
            markStacks: Map<LabyrinthRelicMark, Int>,
            reviveAvailable: Boolean,
            alphaRupee: Int?,
            passEstimator: BattlePassEstimator?,
            estimatorTag: String = "",
            targetScore: Long = route?.targetScore ?: 0L,
            cursor: Long? = route?.currentBlockId,
            resolvedCursor: Boolean = false,
            openShop: ShopVisitState? = null,
            walletEvidence: com.landosol.toolbox.labyrinth.WalletEvidence? = null,
            confirmedCounts: ScoreCounts = ScoreCounts(),
            eventExam: BattleExam? = null,
            visited: Set<Long> = emptySet(),
            ownedCharacterIds: Set<String> = emptySet(),
            reviveUsed: Int = 0,
            shopPolicy: ShopPlanningPolicy = route?.shopPolicy ?: ShopPlanningPolicy(),
            forShop: Boolean = false,
            openingRandomRelicObserved: Boolean? = null,
            blockedCharacterIds: Set<String> = emptySet(),
        ): LabyrinthRunPlanningContext {
            val nodes = allNodes.ifEmpty { route?.toLabyrinthRoute()?.nodes.orEmpty() }
                .sortedWith(compareBy<LabyrinthMapNode> { it.area }.thenBy { it.column }.thenBy { it.blockId })
            val cursorNode = cursor?.let { id -> nodes.firstOrNull { it.blockId == id } }
            val effectiveArea = currentArea ?: cursorNode?.area
                ?: route?.nodes?.firstOrNull { it.blockId == cursor }?.area ?: 1
            // Only official-score routes replan at forks. Value/template runs will follow the saved path.
            val fixedPath = route?.takeIf { (forShop || cursorNode?.blockType == Node.EVENT) && cursor != null &&
                it.evaluationMode != LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP }
                ?.toLabyrinthRoute()?.nodes?.dropWhile { it.blockId != cursor }
            val graph = when {
                fixedPath != null -> fixedPath.takeIf { it.isNotEmpty() }?.toFixedPlanningGraph()
                cursor == null -> nodes.takeIf { it.isNotEmpty() }?.toPlanningRouteGraph()
                else -> buildForwardReachableGraph(nodes, cursor, route?.area3BossIds.orEmpty().toSet(),
                    route?.area5BossIds.orEmpty().toSet(), route?.remainingPolicy(visited))
            }
            val growth = mutableSetOf<Long>()
            val exams = mutableListOf<BattleExam>()
            val shops = mutableListOf<ReachableShop>()
            val settings = ScoreSettings.currentOfficial()
            val difficulty = route?.difficulty ?: 5
            val finalArea = if (difficulty == 1) 3 else 5
            for (id in graph?.order.orEmpty()) {
                val node = requireNotNull(graph).nodes.getValue(id)
                if (node.area < effectiveArea || (resolvedCursor && node.blockId == cursor && node.blockId != openShop?.blockId)) continue
                val immediate = node.area == effectiveArea && id !in growth
                if (!immediate || node.blockType !in listOf(Node.START, Node.CLEAR, Node.UNKNOWN))
                    growth.addAll(graph.children.getValue(id))
                if (shopPolicy.buyRelics && node.blockType == Node.SHOP) {
                    shops += ReachableShop(node.blockId, node.area, shopPolicy.refreshLimit(node.area, settings), refreshesUsed = openShop?.takeIf {
                        it.blockId == node.blockId }?.refreshesUsed ?: 0)
                }
                val boss = node.blockType == Node.BOSS
                val ex = node.blockType == Node.EX_BATTLE
                if (boss || ex || node.blockType == Node.NORMAL_BATTLE)
                    exams += BattleExam(node.questId ?: BattleExam.UNRECOGNIZED_QUEST, node.area, boss, isFinalBoss = boss && node.area == finalArea,
                        maxTeams = if (boss) 3 else 1, isEx = ex, blockId = node.blockId, immediateAssets = immediate)
            }
            val selected = route?.blockIds?.toSet()
            val remainingShops = shops.distinctBy { it.blockId }.count { selected == null || it.blockId in selected }
            val enhanceNodeIds = route?.openingRelics?.enhanceNodeIds
            val enhanceNode21 = 21 in enhanceNodeIds.orEmpty()
            val ticks = baseScore(settings, confirmedCounts) * settings.scoreRates.getValue(difficulty)
            val relics = observedRelicIds.toSortedSet()
            val marks = markStacks.toSortedMap()
            val fingerprint = buildString {
                append(enabled).append('|').append(route?.enterId).append('|').append(route?.guildId).append('|')
                append(difficulty).append('|').append(effectiveArea).append('|')
                append(exams.joinToString(",") { "${it.area}:${it.questId}" }).append('|')
                append(remainingShops).append('|').append(enhanceNodeIds?.sorted()).append('|').append(reviveAvailable).append('|')
                append(relics.joinToString(",")).append('|')
                append(marks.entries.joinToString(",") { "${it.key.name}:${it.value}" }).append('|')
                append(alphaRupee).append('|').append(passEstimator != null).append('|').append(estimatorTag).append('|')
                append(shopPolicy).append('|').append(targetScore).append('|').append(cursor).append('|').append(openShop).append('|')
                append(assetFingerprint(ownedCharacterIds, relics)).append('|')
                append(graph?.hashCode()).append('|').append(visited.sorted()).append('|')
                append(walletEvidence?.revision).append('|').append(ticks).append('|').append(eventExam).append('|').append(openingRandomRelicObserved)
            }
            return LabyrinthRunPlanningContext(
                enabled, difficulty, effectiveArea, exams.distinctBy { it.blockId }, remainingShops, enhanceNode21, reviveAvailable,
                relics, marks, alphaRupee, passEstimator = passEstimator, cacheFingerprint = fingerprint,
                targetScore = targetScore, enhanceNodeIds = enhanceNodeIds, reachableShops = shops.distinctBy { it.blockId },
                cursorBlockId = cursor, openShop = openShop, walletEvidence = walletEvidence,
                confirmedPts = ticks / 100, scoreRemainder = (ticks % 100).toInt(), eventExam = eventExam,
                guildId = route?.guildId ?: 0, remainingGraph = graph,
                selectedShops = shops.filter { selected == null || it.blockId in selected }.distinctBy { it.blockId },
                selectedExams = exams.filter { selected == null || it.blockId in selected }.distinctBy { it.blockId }.map { it.copy(sequential = true) },
                confirmedBlockIds = visited, confirmedAreaIds = confirmedCounts.areaIds(settings), reviveUsed = reviveUsed, shopPolicy = shopPolicy,
                selectedSuccessors = if (forShop) route?.blockIds.orEmpty().zipWithNext().toMap() else emptyMap(),
                openingRandomRelicObserved = openingRandomRelicObserved,
                blockedCharacterIds = blockedCharacterIds,
            )
        }
    }
}
