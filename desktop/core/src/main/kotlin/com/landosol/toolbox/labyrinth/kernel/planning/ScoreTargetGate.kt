package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs

enum class ScoreTargetStage {
    OPENING,
    MID_RUN,
}

data class ScoreTargetGateConfig(
    val lambdaRate: Double = 0.0,
    val minOpeningReachProb: Double = 0.01,
    val minMidRunReachProb: Double = 0.02,
    val openingNormalWinProb: Double = 0.995,
    val openingExWinProb: Double = 0.98,
    val openingBossWinProb: Double = 0.99,
    val midRunNormalWinProb: Double = 0.995,
    val midRunExWinProb: Double = 0.98,
    val midRunBossWinProb: Double = 0.99,
    val strictProbabilityScreening: Boolean = false,
    val shopPolicy: ShopPlanningPolicy = ShopPlanningPolicy(),
    /** Ceiling quantile (`1.0` = strict monotonic upper bound; `< 1.0` = practical quantile ceiling). */
    val ceilingQuantile: Double = 1.0,
    /** Fallback battle remaining seconds for ceiling when no NN estimate is available. */
    val fallbackCeilingRemainingSec: Double = 90.0,
) {
    init {
        require(lambdaRate.isFinite() && lambdaRate >= 0.0)
        require(minOpeningReachProb in 0.0..1.0 && minMidRunReachProb in 0.0..1.0)
        require(openingNormalWinProb in 0.0..1.0 && openingExWinProb in 0.0..1.0 && openingBossWinProb in 0.0..1.0)
        require(midRunNormalWinProb in 0.0..1.0 && midRunExWinProb in 0.0..1.0 && midRunBossWinProb in 0.0..1.0)
        require(ceilingQuantile.isFinite() && ceilingQuantile in 0.5..1.0)
        require(fallbackCeilingRemainingSec.isFinite() && fallbackCeilingRemainingSec in 0.0..90.0)
    }
}

data class ScoreTargetEvaluation(
    val stage: ScoreTargetStage,
    val targetScore: Long,
    val confirmedPts: Long,
    val expectedScore: Double,
    val hardUpperBound: Long,
    val probReachTarget: Double?,
    val expectedTimeSec: Double,
    val gate: EarlyStopDecision,
    val bestRoute: List<LabyrinthMapNode>,
    val usedModel: Boolean,
) {
    val shouldRetire: Boolean get() = gate.shouldRetire
    fun retireLive(dryRun: Boolean) = shouldRetire && !dryRun
}

fun formatReachProbability(probability: Double?): String {
    if (probability == null || !probability.isFinite()) return "未计算"
    if (probability > 0.0 && probability < 0.0001) return "<0.01%"
    val percent = BigDecimal.valueOf(probability.coerceIn(0.0, 1.0)).movePointRight(2)
    return percent.setScale(2, RoundingMode.DOWN).stripTrailingZeros().toPlainString() + "%"
}

fun applyScoreTargetGate(
    stage: ScoreTargetStage,
    targetScore: Long,
    confirmedPts: Long,
    routeResult: RouteDpResult,
    config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    planningState: PlanningState? = null,
): EarlyStopDecision {
    if (targetScore <= 0L) {
        return EarlyStopDecision(PlanningDecision.ACCEPT, "刷分目标未开启")
    }
    val upper = routeResult.hardUpperBound
    if (upper < targetScore) return EarlyStopDecision(PlanningDecision.RETIRE,
        "单条可达路径的分数上界 $upper 低于目标 $targetScore")
    if (!config.strictProbabilityScreening) return EarlyStopDecision(PlanningDecision.ACCEPT,
        "单条可达路径的分数上界 $upper 已达到目标 $targetScore")
    val minProb = when (stage) {
        ScoreTargetStage.OPENING -> config.minOpeningReachProb
        ScoreTargetStage.MID_RUN -> config.minMidRunReachProb
    }
    val pct = formatReachProbability(routeResult.probReachTarget)
    val exp = routeResult.expectedScore.takeIf(Double::isFinite)?.toLong()
    val expPart = exp?.let { "期望 $it，" }.orEmpty()
    if (!routeResult.probReachTarget.isFinite()) {
        val reason = if (exp == null) {
            "分数上界 $upper 已达到目标 $targetScore，后台计算达标率中"
        } else {
            "刷分目标 $targetScore 概率筛选未穷尽候选路径，保守保留（${expPart}上界 $upper）"
        }
        return EarlyStopDecision(PlanningDecision.ACCEPT, reason)
    }
    if (routeResult.probReachTarget < minProb) {
        val minPct = formatReachProbability(minProb)
        return EarlyStopDecision(
            PlanningDecision.RETIRE,
            "刷分目标 $targetScore 达标概率 $pct 低于门禁 $minPct（${expPart}上界 $upper）",
        )
    }
    return EarlyStopDecision(
        PlanningDecision.ACCEPT,
        "刷分目标 $targetScore 可达（达标率 $pct，${expPart}上界 $upper）",
    )
}

fun evaluateOpeningScoreTarget(
    graph: RouteGraph,
    difficulty: Int,
    targetScore: Long,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    guildId: Int = 0,
    enhanceNodeIds: Set<Int>? = null,
    config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
): ScoreTargetEvaluation {
    val evaluation = evaluateOfficialScoreRoute(graph, difficulty, settings, guildId, enhanceNodeIds,
        config = config, targetScore = targetScore, maxStates = maxStates, checkCancelled = checkCancelled,
        allowCeilingShortCircuit = true, includeDistribution = false)
    return evaluation.targetEvaluation(ScoreTargetStage.OPENING, targetScore, config)
}

fun evaluateMidRunScoreTarget(
    remainingRouteNodes: List<LabyrinthMapNode>,
    confirmedCounts: ScoreCounts,
    difficulty: Int,
    targetScore: Long,
    planningState: PlanningState,
    passEstimator: BattlePassEstimator? = null,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    shelfModel: ShopShelfModel? = null,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    ceilingOnly: Boolean = false,
    checkCancelled: (() -> Unit)? = null,
): ScoreTargetEvaluation {
    val (confirmedPts, scoreRemainder) = confirmedPointsAndRemainder(confirmedCounts, settings, difficulty)

    if (remainingRouteNodes.isEmpty()) {
        val hit = if (targetScore <= 0L || confirmedPts >= targetScore) 1.0 else 0.0
        val emptyDp = RouteDpResult(
            bestRoute = emptyList(),
            scoreDistribution = mapOf(confirmedPts to 1.0),
            expectedScore = confirmedPts.toDouble(),
            clearProb = 1.0,
            probReachTarget = hit,
            expectedTimeSec = 0.0,
            hardUpperBound = confirmedPts,
            numBuckets = 300L,
            bucketSize = maxOf(1L, scoreGcd(settings, difficulty)).toDouble(),
            policy = emptyMap(),
        )
        val gate = applyScoreTargetGate(ScoreTargetStage.MID_RUN, targetScore, confirmedPts, emptyDp, config, planningState)
        return ScoreTargetEvaluation(
            stage = ScoreTargetStage.MID_RUN,
            targetScore = targetScore,
            confirmedPts = confirmedPts,
            expectedScore = emptyDp.expectedScore,
            hardUpperBound = emptyDp.hardUpperBound,
            probReachTarget = if (targetScore <= 0L) null else emptyDp.probReachTarget,
            expectedTimeSec = emptyDp.expectedTimeSec,
            gate = gate,
            bestRoute = emptyList(),
            usedModel = false,
        )
    }

    return try {
        evaluateOfficialScoreRoute(remainingRouteNodes.toFixedPlanningGraph(), difficulty, settings,
            planningState = planningState.copy(confirmedAreaIds = confirmedCounts.areaIds(settings)),
            passEstimator = passEstimator, config = config, confirmedPts = confirmedPts, scoreRemainder = scoreRemainder,
            shelfModel = shelfModel, targetScore = targetScore, maxStates = maxStates,
            checkCancelled = checkCancelled,
            allowCeilingShortCircuit = targetScore > 0L, includeDistribution = false, ceilingOnly = ceilingOnly)
            .targetEvaluation(ScoreTargetStage.MID_RUN, targetScore, config)
    } catch (e: OfficialRouteSolverBudgetExceededException) {
        e.keepCurrentRun(targetScore, confirmedPts, "固定路线")
    }
}

internal fun List<LabyrinthMapNode>.toFixedPlanningGraph(): RouteGraph = mapIndexed { index, node ->
    val next = getOrNull(index + 1)
    node.copy(nextBlockIds = listOfNotNull(next?.blockId), isAreaLastPoint = next?.area != node.area)
}.toPlanningRouteGraph()

fun evaluateMidRunScoreTargetOnDag(
    allMapNodes: List<LabyrinthMapNode>,
    currentNodeId: Long,
    confirmedCounts: ScoreCounts,
    difficulty: Int,
    targetScore: Long,
    planningState: PlanningState,
    passEstimator: BattlePassEstimator? = null,
    area3BossIds: Set<Int> = emptySet(),
    area5BossIds: Set<Int> = emptySet(),
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    shelfModel: ShopShelfModel? = null,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    ceilingOnly: Boolean = false,
    checkCancelled: (() -> Unit)? = null,
): ScoreTargetEvaluation? {
    val graph = buildForwardReachableGraph(allMapNodes, currentNodeId, area3BossIds, area5BossIds, planningState.remainingPolicy) ?: return null
    val (confirmedPts, scoreRemainder) = confirmedPointsAndRemainder(confirmedCounts, settings, difficulty)
    return try {
        evaluateOfficialScoreRoute(graph, difficulty, settings, planningState = planningState.copy(confirmedAreaIds = confirmedCounts.areaIds(settings)),
            passEstimator = passEstimator, config = config, confirmedPts = confirmedPts, scoreRemainder = scoreRemainder,
            zeroRewardNodeIds = setOf(currentNodeId), shelfModel = shelfModel, targetScore = targetScore,
            maxStates = maxStates, checkCancelled = checkCancelled, allowCeilingShortCircuit = targetScore > 0L,
            includeDistribution = false, ceilingOnly = ceilingOnly)
            .targetEvaluation(ScoreTargetStage.MID_RUN, targetScore, config)
    } catch (e: OfficialRouteSolverBudgetExceededException) {
        e.keepCurrentRun(targetScore, confirmedPts, "全图")
    }
}

private fun OfficialRouteSolverBudgetExceededException.keepCurrentRun(target: Long, confirmed: Long, scope: String) =
    ScoreTargetEvaluation(
        stage = ScoreTargetStage.MID_RUN, targetScore = target, confirmedPts = confirmed,
        expectedScore = Double.NaN, hardUpperBound = hardUpperBound ?: Long.MAX_VALUE,
        probReachTarget = null, expectedTimeSec = 0.0,
        gate = EarlyStopDecision(PlanningDecision.ACCEPT, "${scope}刷分评估超出状态预算，保留当前局"),
        bestRoute = emptyList(), usedModel = false,
    )

private fun confirmedPointsAndRemainder(
    confirmedCounts: ScoreCounts,
    settings: ScoreSettings,
    difficulty: Int,
): Pair<Long, Int> {
    val rate = settings.scoreRates.getValue(difficulty).toLong()
    val confirmedBase = baseScore(settings, confirmedCounts)
    val confirmedTicks = Math.multiplyExact(confirmedBase, rate)
    return Math.floorDiv(confirmedTicks, 100L) to Math.floorMod(confirmedTicks, 100L).toInt()
}

private fun OfficialScoreRouteEval.targetEvaluation(stage: ScoreTargetStage, target: Long, config: ScoreTargetGateConfig): ScoreTargetEvaluation {
    val decisions = alternatives.map { applyScoreTargetGate(stage, target, confirmedPts, it, config) }
    val gate = when {
        decisions.any { it.shouldRetire } && decisions.any { !it.shouldRetire } ->
            EarlyStopDecision(PlanningDecision.ACCEPT, "余额或强化状态未确认，可能达到门禁")
        decisions.isNotEmpty() && decisions.all { it.shouldRetire } ->
            applyScoreTargetGate(stage, target, confirmedPts, dp, config).takeIf { it.shouldRetire } ?: decisions.first()
        else -> applyScoreTargetGate(stage, target, confirmedPts, dp, config)
    }
    val prob = when {
        target <= 0L -> null
        dp.hardUpperBound < target -> 0.0
        else -> dp.probReachTarget.takeIf(Double::isFinite)
    }
    return ScoreTargetEvaluation(stage, target, confirmedPts, dp.expectedScore, dp.hardUpperBound,
        prob, dp.expectedTimeSec, gate, dp.bestRoute, usedModel)
}

data class MidRunRouteReplanResult(
    val bestRemainingRoute: List<LabyrinthMapNode>,
    val expectedScore: Double,
    val incumbentExpectedScore: Double,
    val probReachTarget: Double?,
    val incumbentProbReachTarget: Double?,
    val hardUpperBound: Long,
    val incumbentHardUpperBound: Long,
    val usedModel: Boolean,
    val shouldSwitch: Boolean,
    val reason: String,
)

fun buildForwardReachableGraph(
    allMapNodes: List<LabyrinthMapNode>,
    startNodeId: Long,
    area3BossIds: Set<Int> = emptySet(),
    area5BossIds: Set<Int> = emptySet(),
    policy: com.landosol.toolbox.labyrinth.LabyrinthRoutePolicy? = null,
    remainingRequiredEx: Int = 0,
): RouteGraph? {
    val playable = allMapNodes.filter {
        it.blockId == startNodeId || (it.blockType != Node.CLEAR && it.blockType != Node.UNKNOWN)
    }
    val byId = playable.associateBy(LabyrinthMapNode::blockId)
    val startNode = byId[startNodeId] ?: return null
    val minArea = startNode.area
    val areas = playable.filter { it.area >= minArea }.groupBy(LabyrinthMapNode::area).toSortedMap()
    if (areas.isEmpty()) return null
    val areaList = areas.keys.toList()
    for (i in 0 until areaList.lastIndex) {
        if (areaList[i + 1] != areaList[i] + 1) return null
    }
    val maxArea = areaList.last()
    val lastColByArea = areas.mapValues { (_, list) -> list.maxOf(LabyrinthMapNode::column) }
    val firstColByArea = areas.mapValues { (_, list) -> list.minOf(LabyrinthMapNode::column) }

    fun bossAllowed(node: LabyrinthMapNode): Boolean {
        val allowed = when (node.area) {
            3 -> area3BossIds
            5 -> area5BossIds
            else -> emptySet()
        }
        if (allowed.isEmpty()) return true
        return node.blockType == Node.BOSS &&
            com.landosol.toolbox.labyrinth.LabyrinthBossCatalog.unitIdForQuest(node.area, node.questId) in allowed
    }

    val areaEndNodes = areas.mapValues { (area, list) ->
        val lastCol = lastColByArea.getValue(area)
        list.filter { it.column == lastCol || it.isAreaLastPoint }
    }

    val rawEdges = mutableMapOf<Long, List<Long>>()
    for (area in areaList) {
        val areaNodes = areas.getValue(area)
        val endSet = areaEndNodes.getValue(area)
        val nextAreaStarts = if (area < maxArea) {
            val firstCol = firstColByArea.getValue(area + 1)
            areas.getValue(area + 1).filter { it.column == firstCol }.map(LabyrinthMapNode::blockId)
        } else emptyList()
        for (node in areaNodes) {
            if (node in endSet) {
                val explicitCross = node.nextBlockIds.filter { cid ->
                    byId[cid]?.let { it.area == area + 1 } == true
                }
                rawEdges[node.blockId] = if (explicitCross.isNotEmpty()) explicitCross else nextAreaStarts
            } else {
                rawEdges[node.blockId] = node.nextBlockIds.filter { cid ->
                    byId[cid]?.let { it.area == area && it.column > node.column } == true
                }
            }
        }
    }

    if (policy != null) {
        val required = policy.requiredBlockIds.map { byId[it] ?: return null }.groupBy { it.area }
        fun permitted(n: LabyrinthMapNode) = n.blockId !in policy.forbiddenBlockIds && n.blockType !in policy.forbiddenBlockTypes &&
            (n.column != 3 || policy.acceptsOfficialThirdBlock(n.area, n.blockType)) &&
            required[n.area].orEmpty().none { it.column == n.column && it.blockId != n.blockId }
        for ((id, n) in byId) {
            val columns = required[n.area].orEmpty().map { it.column } + listOfNotNull(3.takeIf { policy.enforcesOfficialThirdBlock(n.area) })
            rawEdges[id] = rawEdges[id].orEmpty().filter { child ->
                val to = byId.getValue(child)
                permitted(n) && permitted(to) && columns.none { it > n.column && (to.area != n.area || it < to.column) }
            }
        }
        if (!permitted(startNode)) return null
    }

    val forward = linkedSetOf<Long>()
    val queue = ArrayDeque<Long>()
    forward.add(startNodeId)
    queue.addLast(startNodeId)
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        for (child in rawEdges[cur].orEmpty()) {
            if (forward.add(child)) queue.addLast(child)
        }
    }

    val reverseParents = mutableMapOf<Long, MutableList<Long>>()
    for ((u, vs) in rawEdges) {
        if (u !in forward) continue
        val uNode = byId.getValue(u)
        if (uNode in areaEndNodes.getValue(uNode.area) && !bossAllowed(uNode)) continue
        for (v in vs) {
            if (v in forward) reverseParents.getOrPut(v) { mutableListOf() }.add(u)
        }
    }
    val valid = linkedSetOf<Long>()
    val backQueue = ArrayDeque<Long>()
    val maxEnds = areaEndNodes.getValue(maxArea)
    for (end in maxEnds) {
        if (end.blockId in forward && bossAllowed(end)) {
            valid.add(end.blockId)
            backQueue.addLast(end.blockId)
        }
    }
    while (backQueue.isNotEmpty()) {
        val cur = backQueue.removeFirst()
        for (p in reverseParents[cur].orEmpty()) {
            if (valid.add(p)) backQueue.addLast(p)
        }
    }
    if (startNodeId !in valid) return null

    val order = valid.sortedWith(compareBy<Long> { byId.getValue(it).area }.thenBy { byId.getValue(it).column })
    val edges = order.associateWith { rawEdges.getValue(it).filter(valid::contains) }
    val graph = RouteGraph(byId.filterKeys(valid::contains), edges, listOf(startNodeId), order,
        areaEndNodes.values.flatten().mapTo(mutableSetOf()) { it.blockId }.intersect(valid),
        maxEnds.filter { it.blockId in valid && bossAllowed(it) }.mapTo(mutableSetOf()) { it.blockId })
    // The product graph counts its start node. The caller's deficit already accounts for it.
    val deficit = remainingRequiredEx.coerceAtLeast(0)
    if (deficit > 0 && deficit > valid.count { it != startNodeId && byId.getValue(it).blockType == Node.EX_BATTLE }) return null
    val exIncludingStart = if (deficit > 0 && startNode.blockType == Node.EX_BATTLE) deficit + 1 else deficit
    return graph.withOpeningRequirements(policy?.requiredBlockTypes.orEmpty(), exIncludingStart).graph
}

fun replanMidRunRouteFromCurrentNode(
    allMapNodes: List<LabyrinthMapNode>,
    incumbentRemainingRoute: List<LabyrinthMapNode>?,
    currentNodeId: Long,
    confirmedCounts: ScoreCounts,
    difficulty: Int,
    targetScore: Long,
    planningState: PlanningState,
    passEstimator: BattlePassEstimator? = null,
    area3BossIds: Set<Int> = emptySet(),
    area5BossIds: Set<Int> = emptySet(),
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    shelfModel: ShopShelfModel? = null,
    maxStates: Int = MAX_MID_RUN_REPLAN_STATES,
    onLegalForkEntered: (() -> Unit)? = null,
    onScoreTargetEvaluated: ((ScoreTargetEvaluation) -> Unit)? = null,
    remainingRequiredEx: Int = 0,
): MidRunRouteReplanResult? {
    val dag = buildForwardReachableGraph(allMapNodes, currentNodeId, area3BossIds, area5BossIds,
        planningState.remainingPolicy, remainingRequiredEx) ?: return null
    val start = dag.starts.singleOrNull() ?: return null
    val currentNode = dag.nodes.getValue(start)
    val incumbentMissesEx = incumbentRemainingRoute != null &&
        incumbentRemainingRoute.count { it.blockType == Node.EX_BATTLE } < remainingRequiredEx
    // Pruning by EX count can leave a single legal successor at a real fork.
    if (dag.children[start].orEmpty().size < 2 && !(remainingRequiredEx > 0 &&
            (incumbentMissesEx || incumbentRemainingRoute == null) && currentNode.nextBlockIds.distinct().size >= 2)) return null
    onLegalForkEntered?.invoke()

    val incumbentGraph = incumbentRemainingRoute?.takeUnless { incumbentMissesEx }?.let { remaining ->
        val linearRaw = listOf(currentNode) + remaining
        if (linearRaw.map { it.blockId }.distinct().size != linearRaw.size) return null
        try {
            linearRaw.toFixedPlanningGraph()
        } catch (_: IllegalArgumentException) {
            return null
        }
    }
    val (confirmedPts, scoreRemainder) = confirmedPointsAndRemainder(confirmedCounts, settings, difficulty)
    val zeroSet = setOf(currentNodeId)

    val state = planningState.copy(confirmedAreaIds = confirmedCounts.areaIds(settings))
    fun evaluate(graph: RouteGraph) = evaluateOfficialScoreRoute(graph, difficulty, settings, planningState = state,
        passEstimator = passEstimator, config = config, zeroRewardNodeIds = zeroSet, confirmedPts = confirmedPts,
        scoreRemainder = scoreRemainder, shelfModel = shelfModel, targetScore = targetScore,
        maxStates = maxStates, allowCeilingShortCircuit = true, includeDistribution = false)
    val candidate = try {
        evaluate(dag)
    } catch (e: OfficialRouteSolverBudgetExceededException) {
        if (!config.strictProbabilityScreening) {
            onScoreTargetEvaluated?.invoke(e.keepCurrentRun(targetScore, confirmedPts, "分叉复核"))
        }
        return null
    }
    onScoreTargetEvaluated?.invoke(candidate.targetEvaluation(ScoreTargetStage.MID_RUN, targetScore, config))
    val incumbent = try {
        incumbentGraph?.let(::evaluate)
    } catch (_: OfficialRouteSolverBudgetExceededException) {
        return null
    }
    val candidateDp = candidate.dp
    val incumbentDp = incumbent?.dp
    val usedModel = candidate.usedModel || incumbent?.usedModel == true

    val newNext = candidateDp.bestRoute.getOrNull(1)?.blockId
    val incNext = incumbentRemainingRoute?.firstOrNull()?.blockId
    val branchChanged = newNext != null && (newNext != incNext || incumbentMissesEx) &&
        candidateDp.bestRoute.firstOrNull()?.blockId == currentNodeId
    fun isFeasible(dp: RouteDpResult): Boolean = when {
        targetScore <= 0L -> true
        dp.hardUpperBound < targetScore -> false
        config.strictProbabilityScreening -> !dp.probReachTarget.isFinite() || dp.probReachTarget >= config.minMidRunReachProb
        else -> true
    }
    val switchByTarget = if (incumbentDp == null) {
        true
    } else {
        val incFeasible = isFeasible(incumbentDp)
        val candFeasible = isFeasible(candidateDp)
        when {
            !incFeasible && candFeasible -> true
            incFeasible && !candFeasible -> false
            else -> candidateDp.expectedScore > incumbentDp.expectedScore + REPLAN_SCORE_HYSTERESIS
        }
    }
    val shouldSwitch = branchChanged && switchByTarget
    val reason = when {
        shouldSwitch && incumbentMissesEx -> "原路线无法满足剩余 ${remainingRequiredEx} 个地图 EX，改走满足条件的路线"
        shouldSwitch && incumbentDp == null -> "当前位置已偏离原路线，下一节点为 #$newNext"
        shouldSwitch -> "岔路重规划：下一节点由 #$incNext 切换为 #$newNext"
        else -> "维持原路线"
    }
    return MidRunRouteReplanResult(
        bestRemainingRoute = candidateDp.bestRoute,
        expectedScore = candidateDp.expectedScore,
        incumbentExpectedScore = incumbentDp?.expectedScore ?: Double.NaN,
        probReachTarget = if (targetScore <= 0L) null else candidateDp.probReachTarget.takeIf { it.isFinite() },
        incumbentProbReachTarget = if (targetScore <= 0L) null else incumbentDp?.probReachTarget?.takeIf { it.isFinite() },
        hardUpperBound = candidateDp.hardUpperBound,
        incumbentHardUpperBound = incumbentDp?.hardUpperBound ?: 0L,
        usedModel = usedModel,
        shouldSwitch = shouldSwitch,
        reason = reason,
    )
}

private const val REPLAN_SCORE_HYSTERESIS = 200.0
private const val REPLAN_PROB_HYSTERESIS = 0.02
// Includes the compact wallet table shared by all branches of this fork.
private const val MAX_MID_RUN_REPLAN_STATES = 20_000
