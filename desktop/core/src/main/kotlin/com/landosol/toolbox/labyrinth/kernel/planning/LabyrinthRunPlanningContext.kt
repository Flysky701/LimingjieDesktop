package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRouteEvaluationMode
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode

data class ReachableShop(val blockId: Long, val area: Int, val maxRefreshes: Int = 2, val refreshesUsed: Int = 0)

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
    val cacheFingerprint: String,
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
) {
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
                    exams += BattleExam(node.questId ?: BattleExam.UNRECOGNIZED_QUEST, node.area, boss, isFinalBoss = boss && node.area == 5,
                        maxTeams = if (boss) 3 else 1, isEx = ex, blockId = node.blockId, immediateAssets = immediate)
            }
            val selected = route?.blockIds?.toSet()
            val remainingShops = shops.distinctBy { it.blockId }.count { selected == null || it.blockId in selected }
            val enhanceNodeIds = route?.openingRelics?.enhanceNodeIds
            val enhanceNode21 = 21 in enhanceNodeIds.orEmpty()
            val difficulty = route?.difficulty ?: 5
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
                append(walletEvidence?.revision).append('|').append(ticks).append('|').append(eventExam)
            }
            return LabyrinthRunPlanningContext(
                enabled, difficulty, effectiveArea, exams.distinctBy { it.blockId }, remainingShops, enhanceNode21, reviveAvailable,
                relics, marks, alphaRupee, passEstimator = passEstimator, cacheFingerprint = fingerprint,
                targetScore = targetScore, enhanceNodeIds = enhanceNodeIds, reachableShops = shops.distinctBy { it.blockId },
                cursorBlockId = cursor, openShop = openShop, walletEvidence = walletEvidence,
                confirmedPts = ticks / 100, scoreRemainder = (ticks % 100).toInt(), eventExam = eventExam,
                guildId = route?.guildId ?: 0, remainingGraph = graph,
                selectedShops = shops.filter { selected == null || it.blockId in selected }.distinctBy { it.blockId },
                selectedExams = exams.filter { selected == null || it.blockId in selected }.distinctBy { it.blockId },
                confirmedBlockIds = visited, confirmedAreaIds = confirmedCounts.areaIds(settings), reviveUsed = reviveUsed, shopPolicy = shopPolicy,
            )
        }
    }
}
