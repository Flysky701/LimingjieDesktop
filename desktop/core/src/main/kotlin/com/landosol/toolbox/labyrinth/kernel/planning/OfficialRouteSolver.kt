package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode

data class OfficialScoreRouteEval(
    val dp: RouteDpResult, val usedModel: Boolean, val confirmedPts: Long,
    val alternatives: List<RouteDpResult> = emptyList(),
)

private data class Assets(val roles: Set<String>, val relics: Set<Int>, val concrete: Boolean,
    val marks: Map<com.landosol.toolbox.labyrinth.LabyrinthRelicMark, Int> = emptyMap())
private data class Position(val ticks: Long, val gold: Int, val revive: Boolean, val assets: Assets, val reviveUsed: Int = 0)
private data class Action(val price: Int, val base: Long, val assets: Assets)
private class Settlement(val get: Lazy<Map<Long, Double>>) {
    constructor(points: Long) : this(lazyOf(mapOf(points to 1.0)))
}
private data class Forecast(
    val settlement: Settlement, val score: Double, val hit: Double, val clear: Double, val time: Double,
    val route: List<LabyrinthMapNode> = emptyList(),
)
/** Collection-only priors from the no-downstream-shop settlement model. Units are
 * pre-multiplier 100-point steps. Cash is accounted for separately at every visit. */
private val normalDrops = mapOf(0 to .60, 1 to .30, 2 to .10)
private val exDrops = mapOf(2 to .50, 3 to .35, 4 to .15)
private val bossDrops = mapOf(3 to .65, 4 to .35)
private val linkDrops = mapOf(1 to .10, 2 to .40, 3 to .40, 4 to .10)
private val relicDrops = mapOf(2 to .80, 3 to .15, 4 to .05)
private val wipe = Forecast(Settlement(0L), 0.0, 0.0, 0.0, 0.0)

// Bound the three-row shelf by pricing every imprint and relic at its cheapest tier.
private val area4CeilingShelves = (0..3).map { relicSlots ->
    List(relicSlots) { ShopItem("area4-relic-$it", ShopItemKind.RELIC_1STAR, 1800) } +
        List(9 - relicSlots) { ShopItem("area4-imprint-$it", ShopItemKind.ROLE_IMPRINT, 1200) }
}

private fun enhancementAlternatives(known: Set<Int>?, state: PlanningState?): List<Set<Int>> =
    OpeningEconomy.alternatives(known).filter { ids ->
        state == null || known != null || ((!state.enhanceNode21 || 21 in ids) &&
            (state.relicIds.none { it in 50001..50010 } || 31 in ids))
    }

private fun canInferRevive(state: PlanningState?, relics: Set<Int>): Boolean =
    REVIVE_RELIC_ID in relics && (state == null || (state.reviveUsed == 0 && REVIVE_RELIC_ID !in state.relicIds))

private fun mix(values: List<Pair<Double, Forecast>>): Forecast {
    if (values.size == 1 && values[0].first == 1.0) return values[0].second
    var score = 0.0
    var hit = 0.0
    var clear = 0.0
    var time = 0.0
    var weight = -1.0
    var route = emptyList<LabyrinthMapNode>()
    for ((p, v) in values) {
        if (p <= 0) continue
        score += p * v.score
        hit += p * v.hit
        clear += p * v.clear
        time += p * v.time
        if (v.route.isNotEmpty() && p * v.clear > weight) {
            route = v.route
            weight = p * v.clear
        }
    }
    val settlement = Settlement(lazy(LazyThreadSafetyMode.NONE) {
        val pmf = mutableMapOf<Long, Double>()
        for ((p, v) in values) if (p > 0) for ((points, mass) in v.settlement.get.value)
            pmf[points] = pmf.getOrDefault(points, 0.0) + p * mass
        pmf
    })
    return Forecast(settlement, score, hit, clear, time, route)
}

/** A shelf is observed before choosing a basket. Only baskets with the same future assets and
 * no advantage in either collection or remaining coins can be discarded. */
private class ShopBaskets(val settings: ScoreSettings, val discount: ShopDiscountModel) {
    private val cache = mutableMapOf<Pair<List<ShopItem>, Assets>, List<Action>>()
    fun on(shelf: List<ShopItem>, owned: Assets): List<Action> = cache.getOrPut(shelf to owned) {
        var baskets = listOf(Action(0, 0, owned))
        for (item in shelf) {
            val price = discount.price(item.basePrice)
            baskets = (baskets + baskets.map { prior ->
                val role = item.characterId?.let(::canonicalLabyrinthRoleId)
                val relic = item.relicId
                val assets = prior.assets
                val duplicate = if (item.isRelic) relic != null && relic in assets.relics else role != null && role in assets.roles
                val count = (item.collectionCount - if (duplicate) 1 else 0).coerceAtLeast(0)
                val after = if (count == 0) assets else assets.copy(
                    roles = if (role == null) assets.roles else assets.roles + role,
                    relics = if (relic == null) assets.relics else assets.relics + relic,
                    marks = item.markAward?.takeIf { relic != null && relic !in assets.relics }?.let {
                        assets.marks + (it.mark to (assets.marks.getOrDefault(it.mark, 0) + it.count))
                    } ?: assets.marks,
                    concrete = assets.concrete && count == 1 && (role != null || relic != null))
                Action(prior.price + price, prior.base + count.toLong() *
                    (if (item.isRelic) settings.relicPts else settings.unitPts), after)
            }).groupBy(Action::assets).values.flatMap { alternatives ->
                var best = -1L
                alternatives.sortedWith(compareBy<Action> { it.price }.thenByDescending { it.base }).filter {
                    val improves = it.base > best
                    if (improves) best = it.base
                    improves
                }
            }
        }
        baskets
    }
}

private class OfficialRouteSolver(
    val graph: RouteGraph, val settings: ScoreSettings, val difficulty: Int, val target: Long,
    val config: ScoreTargetGateConfig, val state: PlanningState?, val enhancements: Set<Int>,
    val estimator: BattlePassEstimator?, val shelves: ShopShelfModel, val resolved: Set<Long>,
    private val refreshAllowedInArea: (area: Int, used: Int) -> Boolean = { _, _ -> true },
    private val floorSpecificShelves: Boolean = false,
    private val useOfficialShelfSupport: Boolean = false,
) {
    private fun shelvesAt(id: Long): ShopShelfModel =
        if (floorSpecificShelves && graph.nodes.getValue(id).area == 4) ShopShelfModel.unseenArea4 else shelves

    private fun feeAt(id: Long, used: Int): Int? =
        settings.refreshFeeOrNull(used)?.takeIf { refreshAllowedInArea(graph.nodes.getValue(id).area, used) }
    val rate = settings.scoreRates.getValue(difficulty)
    private val currentRoles = state?.ownedCharacterIds?.mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId)
    private val currentRelics = state?.let { it.relicIds + OpeningEconomy.from(it.guildId, enhancements).relicIds }
    private val cashNeeded = mutableSetOf<Long>().apply {
        for (id in graph.order.asReversed()) if ((graph.nodes.getValue(id).blockType == Node.SHOP || pendingEvent(graph.nodes.getValue(id)) != null) ||
            graph.children.getValue(id).any(::contains)) add(id)
    }
    // With no remaining forks, no inference and anonymous shelves, spending and collection
    // cannot change survival. Ordinary-score policies are invariant to accumulated whole points.
    private val linear = mutableSetOf<Long>().apply {
        for (id in graph.order.asReversed()) {
            val children = graph.children.getValue(id)
            if (children.isEmpty() || (children.size == 1 && children.first() in this)) add(id)
        }
    }
    private val anonymousStock = shelves.shelves.all { (_, items) -> items.all { it.characterId == null && it.relicId == null } } &&
        state?.openShop?.shelf == null
    private fun shift(v: Forecast, by: Long, recomputeHit: Boolean): Forecast {
        if (by == 0L) return v
        val dist = Settlement(lazy(LazyThreadSafetyMode.NONE) {
            val result = mutableMapOf<Long, Double>()
            val fail = 1.0 - v.clear
            for ((pts, mass) in v.settlement.get.value) {
                val alive = if (pts == 0L) (mass - fail).coerceAtLeast(0.0) else mass
                if (alive > 0) result[pts + by] = alive
            }
            if (fail > 0) result[0] = result.getOrDefault(0, 0.0) + fail
            result
        })
        val hit = if (!recomputeHit) v.hit else v.settlement.get.value.entries.sumOf { (pts, p) ->
            if (pts + by < target) 0.0 else if (pts == 0L) (p - (1-v.clear)).coerceAtLeast(0.0) else p
        }
        return v.copy(settlement = dist, score = v.score + by * v.clear, hit = hit)
    }
    private val timing = BattleTimingModel()
    private val nodes = mutableMapOf<Pair<Long, Position>, Forecast>()
    private val visits = mutableMapOf<Triple<Long, Position, Int>, Forecast>()
    private val baskets = mutableMapOf<ShopDiscountModel, ShopBaskets>()
    private val estimates = mutableMapOf<Pair<BattleExam, Position>, PassEstimate?>()
    var usedModel = false
        private set

    private fun value(v: Forecast) = if (target <= 0) v.score else v.hit - config.lambdaRate * v.time
    private fun better(a: Forecast, b: Forecast): Boolean {
        val av = value(a)
        val bv = value(b)
        return av > bv || (av == bv && (a.score > b.score || (a.score == b.score && a.time < b.time)))
    }

    /** Propagate the feasible support independently of pass probabilities and the selected policy.
     * At a merge, only an otherwise identical position with both more money and more points dominates. */
    fun ceiling(initial: Position): Long {
        fun frontier(values: List<Position>): List<Position> = values.groupBy { it.assets }.values.flatMap { group ->
            var best = -1L
            group.sortedWith(compareByDescending<Position> { it.gold }.thenByDescending { it.ticks }).filter {
                if (it.ticks <= best) false else { best = it.ticks; true }
            }
        }
        val incoming = mutableMapOf<Long, MutableList<Position>>()
        graph.starts.forEach { incoming[it] = mutableListOf(initial) }
        var best = 0L
        for (id in graph.order) {
            val n = graph.nodes.getValue(id)
            val skip = n.blockId in resolved || n.blockType in listOf(Node.START, Node.CLEAR, Node.UNKNOWN)
            val at = frontier(incoming.remove(id).orEmpty()).map { before ->
                if (skip) before else reward(before, blockBase(n, id))
            }
            val exits = when {
                n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId) -> {
                    val open = state?.openShop?.takeIf { it.blockId == graph.nodes.getValue(id).blockId }
                    val feasibleShelves = if (useOfficialShelfSupport && n.area == 4)
                        shelvesAt(id).feasibleShelves + area4CeilingShelves else shelvesAt(id).feasibleShelves
                    var fresh = at
                    val leave = mutableListOf<Position>()
                    for (used in (open?.refreshesUsed ?: 0).coerceAtMost(settings.maxShopRefreshes)..settings.maxShopRefreshes) {
                        val stock = open?.shelf?.takeIf { used == open.refreshesUsed }?.let(::listOf)
                            ?: feasibleShelves
                        val bought = frontier(fresh.flatMap { pos ->
                            val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
                            val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount) }
                            stock.flatMap { menu.on(it, pos.assets) }.distinct().filter { it.price <= pos.gold }.map {
                                reward(pos.copy(assets = it.assets), it.base, -it.price)
                            }
                        })
                        leave += bought
                        val fee = feeAt(id, used) ?: break
                        fresh = bought.filter { it.gold >= fee }.map { it.copy(gold = it.gold - fee) }
                        if (fresh.isEmpty()) break
                    }
                    frontier(leave)
                }
                pendingEvent(n)?.let { it in events } == true -> at.flatMap { eventSupport(requireNotNull(pendingEvent(n)), it) }
                skip -> at
                else -> at.flatMap { pos ->
                    val unit = settings.unitPts.toLong()
                    val relic = settings.relicPts.toLong()
                    when (n.blockType) {
                        Node.LINK -> listOf(reward(pos, 4 * unit))
                        Node.RELIC -> listOf(reward(pos, relic + 2 * unit))
                        Node.EVENT -> {
                            // Mutually exclusive outcomes: three successful fishing stages, Jun with
                            // four imprints, the area's arena challenge or a legal slot cash-out.
                            fun coins(base: Int) = if (40009 in pos.assets.relics) base * 7 / 10 else base
                            val first = coins(2000)
                            val second = if (pos.gold + first >= 2000) first - 2000 + coins(4000) else first
                            val prize = if (pos.gold + second >= 4000) second - 4000 + coins(8000) else second
                            val arena = when (n.area) { 1 -> 300; 2 -> 450; 3 -> 600; else -> 750 }
                            listOf(reward(pos, 0, maxOf(prize, coins(3000))), reward(pos, 2 * unit, coins(200)),
                                reward(pos, 5 * unit), reward(pos, 3 * relic), reward(pos, 2 * relic, coins(500)),
                                reward(pos, settings.exPts.toLong(), coins(arena)))
                        }
                        Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS -> {
                            val final = n.blockType == Node.BOSS && n.area == 5
                            val kind = when (n.blockType) {
                                Node.BOSS -> LabyrinthCombatKind.BOSS
                                Node.EX_BATTLE -> LabyrinthCombatKind.EX
                                else -> LabyrinthCombatKind.NORMAL
                            }
                            val coins = BattleIncomeRules.goldOnWin(kind, 1, 90.0, final,
                                EnhancementEffects(enhancements, pos.assets.relics)) ?: 0
                            val pts = when (kind) {
                                LabyrinthCombatKind.NORMAL -> settings.normalPts + relic
                                LabyrinthCombatKind.EX -> settings.exPts + relic + 2 * unit
                                LabyrinthCombatKind.BOSS -> settings.bossPts + if (final) 0L else relic + 2 * unit
                            }
                            listOf(reward(pos, pts, coins))
                        }
                        else -> listOf(pos)
                    }
                }
            }
            if (id in graph.clearEnds) best = maxOf(best, exits.maxOfOrNull { it.ticks / 100 } ?: 0)
            for (child in graph.children.getValue(id)) incoming.getOrPut(child) { mutableListOf() }.addAll(exits)
        }
        return best
    }

    private fun blockBase(n: LabyrinthMapNode, id: Long): Long = settings.blockPts.getValue(n.area).toLong() +
        (if (id in graph.areaEnds && n.area !in state?.confirmedAreaIds.orEmpty()) settings.areaClearPts.getValue(n.area) else 0)

    fun start(pos: Position): Forecast = bestChild(graph.starts, pos)
    fun continueAfterShop(id: Long, pos: Position): Forecast = after(id, pos)
    private fun bestChild(ids: List<Long>, pos: Position): Forecast {
        var best: Forecast? = null
        for (id in ids) {
            val v = node(id, pos)
            if (best == null || better(v, best)) best = v
        }
        return best ?: wipe
    }

    private fun after(id: Long, pos: Position): Forecast {
        val children = graph.children.getValue(id)
        if (children.isNotEmpty()) return bestChild(children, pos)
        if (id !in graph.clearEnds) return wipe
        val pts = Math.floorDiv(pos.ticks, 100)
        return Forecast(Settlement(pts), pts.toDouble(), if (pts >= target) 1.0 else 0.0, 1.0, 0.0)
    }

    private fun reward(pos: Position, base: Long, gold: Int = 0, anonymous: Boolean = false) =
        pos.copy(ticks = pos.ticks + base * rate, gold = pos.gold + gold,
            assets = if (anonymous && pos.assets.concrete) pos.assets.copy(concrete = false) else pos.assets)

    private fun shop(id: Long, pos: Position, used: Int): Forecast = visits.getOrPut(Triple(id, pos, used)) {
        val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
        val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount) }
        val open = state?.openShop?.takeIf { it.blockId == graph.nodes.getValue(id).blockId && it.refreshesUsed == used }
        val stock = open?.shelf?.let { listOf(1.0 to it) } ?: shelvesAt(id).shelves
        val fee = feeAt(id, used)
        val actions = mutableMapOf<Action, Forecast>()
        fun evaluate(basket: Action): Forecast = actions.getOrPut(basket) {
            val bought = reward(pos.copy(assets = basket.assets,
                revive = pos.revive || (pos.reviveUsed == 0 && REVIVE_RELIC_ID in basket.assets.relics && REVIVE_RELIC_ID !in pos.assets.relics)),
                basket.base, -basket.price)
            val exit = after(id, bought)
            if (fee == null || bought.gold < fee) exit else {
                val refresh = shop(id, bought.copy(gold = bought.gold - fee), used + 1)
                val timed = refresh.copy(time = refresh.time + 1.0)
                if (better(timed, exit)) timed else exit
            }
        }
        val outcomes = stock.filter { it.first > 0 }.map { (p, shelf) ->
            var best: Forecast? = null
            for (basket in menu.on(shelf, pos.assets)) {
                if (basket.price > pos.gold) continue
                val v = evaluate(basket)
                if (best == null || better(v, best)) best = v
            }
            p to requireNotNull(best)
        }
        mix(outcomes)
    }

    private fun node(id: Long, incoming: Position): Forecast {
        val pos = if (incoming.gold != 0 && id !in cashNeeded && (estimator == null || !incoming.assets.concrete))
            incoming.copy(gold = 0) else incoming
        val fixedAssets = estimator == null || !pos.assets.concrete
        val noDecisions = id in linear && id !in cashNeeded && fixedAssets
        val affine = target <= 0 && id in linear && fixedAssets && anonymousStock
        val by = if (noDecisions || affine) pos.ticks / 100 else 0L
        val key = if (by == 0L) pos else pos.copy(ticks = pos.ticks % 100)
        val result = nodes.getOrPut(id to key) { resolveNode(id, key) }
        return shift(result, by, target > 0)
    }

    private fun resolveNode(id: Long, pos: Position): Forecast {
        val n = graph.nodes.getValue(id)
        val skip = n.blockId in resolved
        val scored = !skip && n.blockType !in listOf(Node.CLEAR, Node.UNKNOWN, Node.START)
        val base = if (!scored) 0L else blockBase(n, id)
        val entered = reward(pos, base)
        val v = when {
            n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId) ->
                shop(id, entered, state?.openShop?.takeIf { it.blockId == n.blockId }?.refreshesUsed ?: 0).let {
                    it.copy(time = it.time + if (skip) 0.0 else 12.0)
                }
            pendingEvent(n)?.let { it in events } == true -> event(id, requireNotNull(pendingEvent(n)), entered)
            !scored -> after(id, entered)
            n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS) -> battle(id, n, entered)
            else -> {
                val u = settings.unitPts.toLong()
                val r = settings.relicPts.toLong()
                fun gain(base: Long, coins: Int = 0) = after(id, reward(entered, base, coins, base != 0L))
                val result = when (n.blockType) {
                    Node.LINK -> mix(linkDrops.map { (count, p) -> p to gain(count * u) })
                    Node.RELIC -> mix(relicDrops.map { (steps, p) -> p to gain(r + (steps - 2) * u) })
                    Node.EVENT -> {
                        fun coins(amount: Int) = if (40009 in pos.assets.relics) amount * 7 / 10 else amount
                        mix(listOf(.25 to gain(0, coins(1500)), .25 to gain(0, coins(2000)), .5 to gain(2*u, coins(200))))
                    }
                    else -> gain(0)
                }
                result.copy(time = result.time + 4.0)
            }
        }
        return v.copy(route = listOf(n) + v.route)
    }

    private fun pendingEvent(n: LabyrinthMapNode): Int? =
        state?.pendingEventId?.takeIf { n.blockType == Node.EVENT && n.blockId == state.cursorBlockId }

    /** Convert each realized branch back into the same wallet/asset/score state as map nodes. */
    private fun eventBranches(pos: Position, option: EventOptionSpec): List<Pair<Double, Position>> {
        val s = requireNotNull(state).copy(ownedCharacterIds = pos.assets.roles, relicIds = pos.assets.relics,
            markStacks = pos.assets.marks, reviveUsed = pos.reviveUsed, reviveAvailable = pos.revive,
            confirmedPts = pos.ticks / 100, scoreRemainder = (pos.ticks % 100).toInt(), alphaRupee = pos.gold)
        return option.branches.map { branch ->
            val next = applyEventBranch(s, option.conditionValue, branch, settings)
            val assets = Assets(next.ownedCharacterIds, next.relicIds,
                pos.assets.concrete && branch.newUnits == 0 && branch.newRelics == 0, next.markStacks)
            branch.probability to Position(next.confirmedPts * 100 + next.scoreRemainder, requireNotNull(next.alphaRupee),
                next.reviveAvailable, assets, next.reviveUsed)
        }
    }

    private val events by lazy { officialEventTree(config.midRunNormalWinProb, config.midRunExWinProb, 40009 in currentRelics.orEmpty()) }
    private fun event(id: Long, stage: Int, pos: Position): Forecast {
        var best: Forecast? = null
        for (option in events.getValue(stage).filter { it.conditionValue <= pos.gold }) {
            val branches = eventBranches(pos, option).mapIndexed { i, (p, next) ->
                val branch = option.branches[i]
                val v = branch.nextEventId?.let { event(id, it, next) } ?: after(id, next)
                p to v.copy(time = v.time + option.timeSec + branch.elapsedSec)
            }
            val v = mix(branches)
            if (best == null || better(v, best)) best = v
        }
        return best ?: after(id, pos)
    }

    private fun eventSupport(stage: Int, pos: Position): List<Position> =
        events.getValue(stage).filter { it.conditionValue <= pos.gold }.flatMap { option ->
            eventBranches(pos, option).flatMapIndexed { i, (_, next) ->
                option.branches[i].nextEventId?.let { eventSupport(it, next) } ?: listOf(next)
            }
        }.ifEmpty { listOf(pos) }

    private fun battle(id: Long, n: LabyrinthMapNode, pos: Position): Forecast {
        val boss = n.blockType == Node.BOSS
        val ex = n.blockType == Node.EX_BATTLE
        val final = boss && n.area == 5
        val kind = if (boss) LabyrinthCombatKind.BOSS else if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
        val effects = EnhancementEffects(enhancements, pos.assets.relics)
        val exam = n.questId?.let { BattleExam(it, n.area, boss, isEx = ex, maxTeams = if (boss) 3 else 1, isFinalBoss = final) }
        val canEstimate = state != null && pos.assets.concrete && pos.assets.roles.size >= 5 &&
            (state.currentArea == n.area || pos.assets.roles != currentRoles)
        val estimate = if (estimator != null && exam != null && canEstimate) {
            val key = exam to pos.copy(ticks = 0)
            if (key !in estimates) estimates[key] = estimator.estimate(requireNotNull(state).copy(
                currentArea = n.area, ownedCharacterIds = pos.assets.roles, relicIds = pos.assets.relics,
                alphaRupee = pos.gold, enhanceNodeIds = enhancements, reviveAvailable = pos.revive, reviveUsed = pos.reviveUsed, markStacks = pos.assets.marks), exam)
            estimates[key]?.also { usedModel = true }
        } else null
        val fallbackP = when {
            boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
            ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
            else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
        }
        val seconds = 54.0
        val p = estimate?.pPass ?: fallbackP
        fun payout(team: Int?, sec: Double?) = BattleIncomeRules.goldOnWin(kind, team, sec, final, effects)
        val outcomes = estimate?.outcomes?.takeIf { it.isNotEmpty() } ?: listOf(
            BattleOutcome(p, BattleOutcomeResult.WIN, 1, 1, null, seconds, payout(1, seconds),
                timing.realElapsedSec(BattleOutcomeResult.WIN, 1, 90.0, seconds, 0.0)),
            BattleOutcome(1-p, BattleOutcomeResult.WIPE, 1, null, null, null, 0,
                timing.realElapsedSec(BattleOutcomeResult.WIPE, 1, 90.0, priorTeamsPlaySec = 0.0)))
        val winPts = if (boss) settings.bossPts else if (ex) settings.exPts else settings.normalPts
        // Anonymous drops can add collection score, but do not provide an identity for inference.
        val drops = when {
            final -> mapOf(0 to 1.0)
            boss -> bossDrops
            ex -> exDrops
            else -> normalDrops
        }
        fun attempt(start: Position, retry: Boolean): Forecast {
            val branches = outcomes.filter { it.probability > 0 }.map { o ->
                val result = if (o.result == BattleOutcomeResult.WIN) {
                    val coins = o.goldEstimate ?: payout(o.winningTeamIndex, o.gameRemainingSec) ?: 0
                    mix(drops.map { (steps, chance) ->
                        val base = if (steps >= 2 && (boss || ex)) settings.relicPts + (steps - 2) * settings.unitPts
                            else steps * settings.unitPts
                        chance to after(id, reward(start, (winPts + base).toLong(), coins, !final))
                    })
                } else if (retry) {
                    val again = attempt(start.copy(revive = false, reviveUsed = start.reviveUsed + 1), false)
                    again.copy(time = again.time + (estimate?.retryOverheadSec ?: timing.retrySec))
                } else wipe
                o.probability to result.copy(time = result.time + o.realElapsedSec)
            }
            return mix(branches)
        }
        return attempt(pos, pos.revive && !boss)
    }
}

/** Reuse the same route memo across all candidate wallets and assets from the open shelf. */
internal fun officialShopContinuation(
    planning: LabyrinthRunPlanningContext,
    state: PlanningState,
    config: ScoreTargetGateConfig,
    refreshAllowedInArea: (area: Int, used: Int) -> Boolean,
): ((ShopExitState) -> ShopContinuation)? {
    val graph = planning.remainingGraph ?: return null
    val block = planning.openShop?.blockId ?: planning.cursorBlockId ?: return null
    val id = graph.starts.singleOrNull { graph.nodes.getValue(it).blockId == block } ?: return null
    val node = graph.nodes.getValue(id)
    if (node.blockType != Node.SHOP) return null
    val settings = planning.scoreSettings
    val shelves = planning.regularShopShelfModel ?: ShopShelfModel.forOwnedRelics(planning.observedRelicIds)
    val alternatives = enhancementAlternatives(planning.enhanceNodeIds, state).map { ids ->
        val openingRelics = OpeningEconomy.from(planning.guildId, ids).relicIds
        openingRelics to OfficialRouteSolver(graph, settings, planning.difficulty, planning.targetScore, config,
            state.copy(openShop = null), ids, planning.passEstimator, shelves,
            emptySet(), refreshAllowedInArea, floorSpecificShelves = true)
    }
    val blockPts = if (block in planning.confirmedBlockIds) 0 else settings.blockPts.getValue(node.area)
    val areaPts = if (id in graph.areaEnds && node.area !in state.confirmedAreaIds)
        settings.areaClearPts.getValue(node.area) else 0
    return { exit ->
        val forecasts = alternatives.map { (openingRelics, solver) ->
            val relics = exit.relics + openingRelics
            val inferredPts = (openingRelics - exit.relics).size.toLong() * settings.relicPts
            val newTicks = (blockPts.toLong() + areaPts + inferredPts) * solver.rate
            solver.continueAfterShop(id, Position(exit.scoreTicks + newTicks, exit.gold,
                exit.reviveAvailable || canInferRevive(state, relics),
                Assets(exit.roles, relics, exit.concreteAssets, exit.marks), state.reviveUsed))
        }
        // As in the route evaluator, missing enhancement ownership has no calibrated prior.
        val forecast = forecasts.minBy {
            if (planning.targetScore > 0) it.hit - config.lambdaRate * it.time else it.score
        }
        ShopContinuation(forecast.score, forecast.hit, forecast.time, alternatives.any { (_, solver) -> solver.usedModel })
    }
}

/** Reused when a preview, reroll gate and route witness request the same immutable graph. */
private data class OpeningKey(val nodes: Map<Long, LabyrinthMapNode>, val edges: Map<Long, List<Long>>,
    val starts: List<Long>, val ends: Set<Long>, val clear: Set<Long>, val settings: ScoreSettings,
    val difficulty: Int, val gold: Int, val ticks: Long, val discount: Int, val boost: Boolean,
    val reducedIncome: Boolean, val revive: Boolean, val target: Long, val config: ScoreTargetGateConfig)

private val openingResults = object : LinkedHashMap<OpeningKey, RouteDpResult>(64, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<OpeningKey, RouteDpResult>?) = size > 64
}

fun evaluateOfficialScoreRoute(
    graph: RouteGraph, difficulty: Int, settings: ScoreSettings = ScoreSettings.currentOfficial(),
    guildId: Int = 0, enhanceNodeIds: Set<Int>? = null, planningState: PlanningState? = null,
    passEstimator: BattlePassEstimator? = null, config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    initialGold: Int? = null, zeroRewardNodeIds: Set<Long> = emptySet(), confirmedPts: Long = 0L,
    scoreRemainder: Int = 0, shelfModel: ShopShelfModel? = null, targetScore: Long = 0,
): OfficialScoreRouteEval {
    val state = planningState
    val known = state?.enhanceNodeIds ?: enhanceNodeIds
    val alternatives = enhancementAlternatives(known, state)
    var model = false
    var confirmed = Long.MAX_VALUE
    val results = mutableListOf<RouteDpResult>()
    val projections = mutableListOf<RouteDpResult>()
    data class EconomyKey(val position: Position, val discount: Boolean, val boost: Boolean, val modelNodes: Set<Int>?)
    val evaluated = mutableMapOf<EconomyKey, RouteDpResult>()
    val officialShelves = ShopShelfModel.forOwnedRelics(state?.relicIds.orEmpty())
    val shelves = shelfModel ?: officialShelves
    val supports = state?.walletEvidence?.enhancementBalances.orEmpty().takeIf { support ->
        alternatives.any { OpeningEconomy.mask(it) in support }
    }.orEmpty()
    for (ids in alternatives) {
        val supported = supports[OpeningEconomy.mask(ids)]
        if (supports.isNotEmpty() && supported == null) continue
        val opening = OpeningEconomy.from(state?.guildId ?: guildId, ids)
        val assets = Assets(state?.ownedCharacterIds.orEmpty().mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId),
            state?.relicIds.orEmpty() + opening.relicIds, true, state?.markStacks.orEmpty())
        val inferredRelics = if (state == null) 0 else (opening.relicIds - state.relicIds).size
        val startTicks = if (state != null || confirmedPts != 0L || scoreRemainder != 0)
            confirmedPts * 100 + scoreRemainder + inferredRelics.toLong() * settings.relicPts * settings.scoreRates.getValue(difficulty) else
            (5L * settings.unitPts + (if (31 in ids) 2 else 1) * settings.relicPts) * settings.scoreRates.getValue(difficulty)
        confirmed = minOf(confirmed, startTicks / 100)
        val evidence = state?.walletEvidence
        val exact = initialGold ?: state?.alphaRupee
        val masses = evidence?.masses?.filter { (gold, p) -> p > 0 && (supported == null || gold in supported) }
            ?.takeIf { exact == null && it.isNotEmpty() }
        val balances = (masses?.keys?.toList() ?: listOfNotNull(exact)).ifEmpty {
            listOfNotNull(supported?.first ?: evidence?.minBalance, supported?.last ?: evidence?.maxBalance).distinct().ifEmpty { listOf(opening.gold) }
        }
        val conditional = mutableMapOf<Int, RouteDpResult>()
        for (gold in balances) {
            val revive = state?.reviveAvailable == true || canInferRevive(state, assets.relics)
            val pos = Position(startTicks, gold, revive, assets, state?.reviveUsed ?: 0)
            val key = if (state == null && zeroRewardNodeIds.isEmpty() && shelfModel == null)
                OpeningKey(graph.nodes, graph.children, graph.starts, graph.areaEnds, graph.clearEnds, settings,
                    difficulty, gold, startTicks, (if (21 in ids) 25 else 0) + (if (40003 in assets.relics) 10 else 0), 41 in ids,
                    40009 in assets.relics, pos.revive, targetScore, config) else null
            val economics = EconomyKey(pos, 21 in ids, 41 in ids, ids.takeIf { passEstimator != null })
            val cached = evaluated[economics] ?: key?.let { synchronized(openingResults) { openingResults[it] } }
            if (cached != null) {
                conditional[gold] = cached
                results += cached
                continue
            }
            val policy = OfficialRouteSolver(graph, settings, difficulty, targetScore, config, state,
                ids, passEstimator, shelves, zeroRewardNodeIds, useOfficialShelfSupport = shelves === officialShelves)
            val v = policy.start(pos)
            val bound = policy.ceiling(pos)
            model = model || policy.usedModel
            val result = RouteDpResult(v.route, v.settlement.get.value, v.score, v.clear, v.hit, v.time,
                bound, 300, scoreGcd(settings, difficulty).toDouble(), emptyMap())
            conditional[gold] = result
            results += result
            evaluated[economics] = result
            if (key != null) synchronized(openingResults) { openingResults[key] = result }
        }
        if (masses == null) projections += conditional.values else {
            val total = masses.values.sum()
            val weights = conditional.map { (gold, result) -> masses.getValue(gold) / total to result }
            val pmf = mutableMapOf<Long, Double>()
            for ((p, route) in weights) for ((pts, mass) in route.scoreDistribution)
                pmf[pts] = pmf.getOrDefault(pts, 0.0) + p * mass
            projections += weights.maxBy { it.first }.second.copy(scoreDistribution = pmf,
                expectedScore = weights.sumOf { it.first * it.second.expectedScore },
                expectedTimeSec = weights.sumOf { it.first * it.second.expectedTimeSec },
                probReachTarget = weights.sumOf { it.first * it.second.probReachTarget },
                clearProb = weights.sumOf { it.first * it.second.clearProb })
        }
    }
    // Missing ownership has no calibrated prior. Report the conservative policy projection and
    // test the gate across supported alternatives, keeping the largest feasible ceiling.
    fun objective(v: RouteDpResult) = if (targetScore > 0) v.probReachTarget - config.lambdaRate * v.expectedTimeSec else v.expectedScore
    val low = projections.minBy(::objective)
    val bound = results.maxOf { it.hardUpperBound }
    // At the first actionable fork all still-hidden scenarios must select the same exit.
    // A shop shelf, battle result or collection opens a new observation/decision epoch.
    if (results.size > 1) {
        var parent: Long? = null
        var exits = graph.starts
        var depth = 0
        while (exits.size == 1) {
            val id = exits.single()
            val n = graph.nodes.getValue(id)
            if (n.blockId == state?.openShop?.blockId || (n.blockType == Node.EVENT && state?.pendingEventId != null) ||
                (n.blockId !in zeroRewardNodeIds && n.blockType !in listOf(Node.START, Node.UNKNOWN, Node.CLEAR))) break
            parent = id
            exits = graph.children.getValue(id)
            depth++
        }
        if (exits.size > 1 && results.map { it.bestRoute.getOrNull(depth)?.blockId }.distinct().size > 1) {
            val common = exits.map { exit ->
                val choices = listOf(exit)
                val restricted = RouteGraph(graph.nodes, parent?.let { graph.children + (it to choices) } ?: graph.children,
                    if (parent == null) choices else graph.starts, graph.order, graph.areaEnds, graph.clearEnds)
                evaluateOfficialScoreRoute(restricted, difficulty, settings, guildId, enhanceNodeIds, state, passEstimator,
                    config, initialGold, zeroRewardNodeIds, confirmedPts, scoreRemainder, shelfModel, targetScore)
            }.maxWith(compareBy<OfficialScoreRouteEval> { objective(it.dp) }.thenBy { it.dp.expectedScore })
            return common.copy(dp = common.dp.copy(hardUpperBound = bound),
                alternatives = common.alternatives.zip(results) { chosen, legal -> chosen.copy(hardUpperBound = legal.hardUpperBound) })
        }
    }
    return OfficialScoreRouteEval(low.copy(hardUpperBound = bound), model, confirmed, results)
}
