package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode

/** Reconcile a move acknowledged before an interrupted entry, only on its actual destination. */
internal fun labyrinthCanRecoverConfirmedNodeEntry(
    expectedType: Int,
    page: LabyrinthEntryPageState,
    sourceId: Long?,
    currentId: Long?,
    hasUniqueReachableTarget: Boolean,
    confirmedAt: Long?,
    now: Long,
): Boolean = sourceId != null && sourceId == currentId && hasUniqueReachableTarget &&
    confirmedAt != null && now - confirmedAt in 0..600_000 &&
    labyrinthConfirmsNodeEntry(page) && labyrinthNodeEntryMatchesExpectedType(expectedType, page)

/** Rejoin the saved suffix directly or by forced forward edges. Never choose a new fork by row. */
internal fun LabyrinthRouteJson.continuationThroughObservedSibling(
    source: LabyrinthMapNode,
    targetId: Long,
    observedType: Int,
): List<LabyrinthMapNode>? {
    val targetIndex = nodes.indexOfFirst { it.blockId == targetId }
    if (nodes.getOrNull(targetIndex - 1)?.blockId != source.blockId || targetId !in source.nextBlockIds) return null
    val byId = allNodes.associateBy(LabyrinthNodeJson::blockId)
    val children = source.nextBlockIds.distinct().map { byId[it] ?: return null }
    val actual = children.singleOrNull { it.blockType == observedType } ?: return null
    val target = nodes[targetIndex]
    if (actual.blockId == targetId || actual.area != source.area ||
        actual.column != target.column || actual.column <= source.column) return null

    val continuation = mutableListOf(source, actual.toLabyrinthMapNode())
    for (index in targetIndex + 1 until nodes.size) {
        val from = continuation.last()
        val planned = nodes[index]
        if (planned.blockId in from.nextBlockIds) {
            val rejoined = continuation + nodes.drop(index).map(LabyrinthNodeJson::toLabyrinthMapNode)
            val otherAreas = nodes.filter { it.area != actual.area }.mapTo(mutableSetOf(), LabyrinthNodeJson::blockId)
            val policy = remainingPolicy(otherAreas).copy(
                evaluationMode = evaluationMode ?: return null,
                customNodePlan = customNodePlan,
            )
            val prefix = nodes.take(targetIndex - 1).filter { it.area == actual.area }
                .map(LabyrinthNodeJson::toLabyrinthMapNode)
            return rejoined.takeIf { policy.accepts(actual.area, prefix + rejoined.filter { it.area == actual.area }) }
        }
        val forced = from.nextBlockIds.distinct().singleOrNull()?.let(byId::get) ?: return null
        if (forced.area != from.area || forced.column <= from.column ||
            forced.area != planned.area || forced.column != planned.column) return null
        continuation += forced.toLabyrinthMapNode()
    }
    return null
}
