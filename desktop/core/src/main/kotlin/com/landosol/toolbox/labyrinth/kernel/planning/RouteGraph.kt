package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode

@ConsistentCopyVisibility
data class RouteGraph internal constructor(
    val nodes: Map<Long, LabyrinthMapNode>,
    val children: Map<Long, List<Long>>,
    val starts: List<Long>,
    val order: List<Long>,
    val areaEnds: Set<Long>,
    val clearEnds: Set<Long>,
)

/**
 * Adapts the full map from LabyrinthEnter.map, LabyrinthResume.map or a saved route's toFullMap().
 * Every alternative needs to be present for the planner to evaluate its recorded edges.
 */
fun Iterable<LabyrinthMapNode>.toPlanningRouteGraph(): RouteGraph {
    val byId = mutableMapOf<Long, LabyrinthMapNode>()
    for (node in this) {
        require(byId.put(node.blockId, node) == null) { "Duplicate block ID ${node.blockId}" }
    }
    require(byId.isNotEmpty()) { "Empty map" }

    val areas = byId.values.groupBy(LabyrinthMapNode::area).toSortedMap()
    val floors = areas.keys.toList()
    val starts = mutableMapOf<Int, List<Long>>()
    val areaEnds = mutableSetOf<Long>()
    val lastColumns = mutableMapOf<Int, Int>()
    for ((area, group) in areas) {
        val first = group.minOf(LabyrinthMapNode::column)
        val scored = group.filter { it.blockType != Node.CLEAR && it.blockType != Node.UNKNOWN }
        lastColumns[area] = scored.maxOfOrNull(LabyrinthMapNode::column) ?: first
        starts[area] = group.filter { it.column == first }.map(LabyrinthMapNode::blockId)
    }

    val children = mutableMapOf<Long, List<Long>>()
    val parents = byId.keys.associateWith { mutableListOf<Long>() }
    val clearEnds = mutableSetOf<Long>()
    for ((index, area) in floors.withIndex()) {
        val nextArea = floors.getOrNull(index + 1)
        for (node in areas.getValue(area)) {
            val id = node.blockId
            val edges = node.nextBlockIds.filter { it != Node.CLEAR.toLong() || it in byId }
            for (child in edges) {
                require(child in byId) { "Missing block $child referenced by $id" }
            }
            val crossesArea = edges.any { byId.getValue(it).area != area }
            if (node.blockType != Node.CLEAR && node.blockType != Node.UNKNOWN &&
                (node.isAreaLastPoint || node.column == lastColumns.getValue(area) || crossesArea) &&
                edges.none { child -> byId.getValue(child).let { it.area == area && it.blockType !in listOf(Node.CLEAR, Node.UNKNOWN) } }) {
                areaEnds.add(id)
            }
            val stitched = if (nextArea != null && id in areaEnds && !crossesArea) {
                edges + starts.getValue(nextArea)
            } else {
                edges
            }
            children[id] = stitched.distinct()
            for (child in children.getValue(id)) parents.getValue(child).add(id)
            if (stitched.isEmpty() && nextArea == null && (id in areaEnds || node.blockType == Node.CLEAR)) {
                clearEnds.add(id)
            }
        }
    }
    return RouteGraph(byId, children, starts.getValue(floors.first()), topologicalOrder(parents), areaEnds, clearEnds)
}

private fun topologicalOrder(parents: Map<Long, List<Long>>): List<Long> {
    val pending = mutableMapOf<Long, Int>()
    val successors = mutableMapOf<Long, MutableList<Long>>()
    // Match graphlib's insertion order so converging paths accumulate mass in the same order.
    for ((id, predecessors) in parents) {
        pending[id] = predecessors.size
        for (parent in predecessors) {
            pending.putIfAbsent(parent, 0)
            successors.getOrPut(parent) { mutableListOf() }.add(id)
        }
    }
    val ready = ArrayDeque(pending.filterValues { it == 0 }.keys)
    return buildList {
        while (ready.isNotEmpty()) {
            val id = ready.removeFirst()
            add(id)
            for (child in successors[id].orEmpty()) {
                val count = pending.getValue(child) - 1
                pending[child] = count
                if (count == 0) ready.addLast(child)
            }
        }
        require(size == parents.size) { "Cyclic labyrinth map" }
    }
}

internal data class EligibleRoutes(val graph: RouteGraph?, val attainable: Int)

/** Product states keep original map nodes for receipts and route witnesses. */
internal fun RouteGraph.withOpeningRequirements(requiredTypes: Set<Int>, requiredEx: Int = 0): EligibleRoutes {
    if (requiredTypes.isEmpty() && requiredEx == 0) return EligibleRoutes(this, 0)
    val graph = this
    data class Progress(val pending: Set<Int>, val ex: Int)
    val states = mutableMapOf<Long, MutableMap<Progress, Long>>()
    var nextId = 0L
    fun stateId(block: Long, incoming: Progress): Long {
        val type = graph.nodes.getValue(block).blockType
        val ex = minOf(requiredEx, incoming.ex + if (type == Node.EX_BATTLE) 1 else 0)
        return states.getOrPut(block) { mutableMapOf() }
            .getOrPut(Progress(incoming.pending - type, ex)) { nextId++ }
    }
    val starts = graph.starts.map { stateId(it, Progress(requiredTypes, 0)) }
    val originals = linkedMapOf<Long, LabyrinthMapNode>()
    val children = mutableMapOf<Long, List<Long>>()
    val areaEnds = mutableSetOf<Long>()
    val clearEnds = mutableSetOf<Long>()
    var attainable = -1
    for (block in graph.order) {
        for ((progress, id) in states.remove(block).orEmpty()) {
            originals[id] = graph.nodes.getValue(block)
            children[id] = graph.children.getValue(block).map { stateId(it, progress) }
            if (block in graph.areaEnds) areaEnds += id
            if (block in graph.clearEnds && progress.pending.isEmpty()) {
                attainable = maxOf(attainable, progress.ex)
                if (progress.ex == requiredEx) clearEnds += id
            }
        }
    }
    if (attainable < 0) return EligibleRoutes(null, -1)
    if (attainable < requiredEx) return EligibleRoutes(null, attainable)
    // Histories reaching the same block with identical legal continuations are the same
    // planning state (e.g. all remaining clears already guarantee the sixth EX).
    val representative = mutableMapOf<Long, Long>()
    val suffixes = mutableMapOf<Pair<Long, List<Long>>, Long>()
    for (id in originals.keys.reversed()) {
        val next = children.getValue(id).mapNotNull(representative::get).distinct()
        if (next.isEmpty() && id !in clearEnds) continue
        children[id] = next
        representative[id] = suffixes.getOrPut(originals.getValue(id).blockId to next) { id }
    }
    val viable = representative.values.toSet()
    val expanded = RouteGraph(
        originals.filterKeys(viable::contains), children.filterKeys(viable::contains), starts.mapNotNull(representative::get).distinct(),
        originals.keys.filter(viable::contains), areaEnds.intersect(viable), clearEnds.intersect(viable),
    )
    return EligibleRoutes(expanded, attainable)
}
