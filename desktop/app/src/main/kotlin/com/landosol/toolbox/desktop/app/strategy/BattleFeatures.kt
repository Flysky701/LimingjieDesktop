package com.landosol.toolbox.desktop.app.strategy

import ai.onnxruntime.OnnxJavaType
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.strategy.BATTLE_MODEL_GOLD_CAP
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import kotlin.math.abs

/** One unbatched input, in row-major order. IDs are 32-bit database keys until tensorization. */
internal data class BattleFeature(val type: OnnxJavaType, val shape: List<Int>, val values: DoubleArray)

internal data class ContextFeatures(
    val inputs: Map<String, BattleFeature>,
    val rosterPosByUnitId: Map<Int, Int>,
    val relicIds: List<Int>,
    val gold: Double,
    val ownedNorm: Double,
    val relicPdefSum: Double = 0.0,
    val relicMdefSum: Double = 0.0,
    val relicGoldTerm: Double = 0.0,
    val relicOwnedTerm: Double = 0.0,
    val relicAmpSum: Double = 0.0,
)

private fun indices(ids: List<Int>, scalar: Boolean = false) = BattleFeature(OnnxJavaType.INT64,
    if (scalar) emptyList() else listOf(ids.size), DoubleArray(ids.size) { ids[it].toDouble() })
private fun mask(ids: List<Int>) = BattleFeature(OnnxJavaType.BOOL, listOf(ids.size),
    DoubleArray(ids.size) { (ids[it] != 0).numeric() })
private fun floats(values: List<Double>, vararg shape: Int) =
    BattleFeature(OnnxJavaType.FLOAT, shape.toList(), values.toDoubleArray())
private fun List<Int>.pad(size: Int) = List(size) { getOrElse(it) { 0 } }

internal class BattleFeaturizer(
    val catalog: BattleFeatureCatalog,
    val rosterLength: Int,
    val relicLength: Int,
    val relicFeatDim: Int = catalog.relicFeatureNames.size,
) {
    init { require(rosterLength >= 1 && relicLength >= 0 && relicFeatDim >= 0) }

    private fun width(id: Int) = catalog.units[id]?.width ?: 1_000_000_000
    private val positions = compareBy<Int>({ width(it) }, { it })
    private fun sortedTeam(candidate: List<Int>) = candidate.filterNot { it == 0 }.distinct().sortedWith(positions).take(5)

    fun row(context: BattleValueContext, candidate: List<Int>): Map<String, BattleFeature> {
        val combatOwned = context.combatOwnedUnits.map { it.unitId }
        val eligible = if (context.blockedCharacterIds.isEmpty() && context.totalJoinedUnitCount == null) candidate
            else candidate.filter { id -> context.ownedUnits.any { it.unitId == id } }
        val team = sortedTeam(eligible)
        require(team.size <= rosterLength) { "Team exceeds model roster capacity" }
        val roster = (team + combatOwned.filterNot { it in team }.sortedWith(positions)).pad(rosterLength)
        val contextFeatures = contextFeatures(context, roster)
        return contextFeatures.inputs + teamFeatures(contextFeatures, team)
    }

    fun contextRow(context: BattleValueContext): ContextFeatures {
        val roster = context.combatOwnedUnits.map { it.unitId }.sortedWith(positions).pad(rosterLength)
        return contextFeatures(context, roster)
    }

    fun teamRow(context: ContextFeatures, candidate: List<Int>): Map<String, BattleFeature>? {
        if (candidate.any { it != 0 && it !in context.rosterPosByUnitId }) return null
        return teamFeatures(context, sortedTeam(candidate))
    }

    internal fun canScoreFast(context: ContextFeatures, candidate: List<Int>): Boolean {
        for (i in candidate.indices) {
            val id = candidate[i]
            if (id != 0 && id !in context.rosterPosByUnitId) return false
        }
        return true
    }

    internal fun writeTeamRowInto(
        context: ContextFeatures,
        candidate: List<Int>,
        rowIndex: Int,
        teamRosterPos: LongArray,
        teamSlotMask: ByteArray,
        teamPosMatrix: FloatArray?,
        teamSynergy: FloatArray?,
    ) {
        // Deduplicate non-zero IDs, sort by (width, id), cap at 5 without intermediate List allocations.
        val team = IntArray(5)
        val widths = IntArray(5)
        var size = 0
        for (i in candidate.indices) {
            val id = candidate[i]
            if (id == 0) continue
            var dup = false
            for (k in 0 until size) {
                if (team[k] == id) { dup = true; break }
            }
            if (dup) continue
            val w = width(id)
            if (size < 5) {
                var pos = size
                while (pos > 0 && (widths[pos - 1] > w || (widths[pos - 1] == w && team[pos - 1] > id))) {
                    team[pos] = team[pos - 1]
                    widths[pos] = widths[pos - 1]
                    pos--
                }
                team[pos] = id
                widths[pos] = w
                size++
            } else if (w < widths[4] || (w == widths[4] && id < team[4])) {
                var pos = 4
                while (pos > 0 && (widths[pos - 1] > w || (widths[pos - 1] == w && team[pos - 1] > id))) {
                    team[pos] = team[pos - 1]
                    widths[pos] = widths[pos - 1]
                    pos--
                }
                team[pos] = id
                widths[pos] = w
            }
        }
        val slotBase = rowIndex * 5
        for (s in 0 until 5) {
            if (s < size) {
                teamRosterPos[slotBase + s] = context.rosterPosByUnitId.getValue(team[s]).toLong()
                teamSlotMask[slotBase + s] = 1
            } else {
                teamRosterPos[slotBase + s] = 0L
                teamSlotMask[slotBase + s] = 0
            }
        }
        if (teamPosMatrix != null) {
            var m = rowIndex * 75
            for (i in 0 until 5) {
                val wi = if (i < size) widths[i].toDouble() else 0.0
                for (j in 0 until 5) {
                    if (i < size && j < size) {
                        val diff = widths[j].toDouble() - wi
                        val ad = abs(diff)
                        teamPosMatrix[m++] = (diff / 1000.0).toFloat()
                        teamPosMatrix[m++] = if (ad <= 300.0) 1f else 0f
                        teamPosMatrix[m++] = if (ad <= 400.0) 1f else 0f
                    } else {
                        teamPosMatrix[m++] = 0f
                        teamPosMatrix[m++] = 0f
                        teamPosMatrix[m++] = 0f
                    }
                }
            }
        }
        if (teamSynergy != null) {
            var t1 = 0; var t2 = 0; var t3 = 0; var t4 = 0; var t5 = 0
            var phys = 0; var mag = 0
            var front: CatalogUnit? = null
            for (i in 0 until size) {
                val u = catalog.units[team[i]]
                if (i == 0) front = u
                if (u != null) {
                    when (u.talent) {
                        1 -> t1++; 2 -> t2++; 3 -> t3++; 4 -> t4++; 5 -> t5++
                    }
                    if (u.attackType == 1 || u.features[1] > 0.5) phys++
                    if (u.attackType == 2 || u.features[2] > 0.5) mag++
                }
            }
            val most = maxOf(t1, maxOf(t2, maxOf(t3, maxOf(t4, t5))))
            val denom = maxOf(1, size).toDouble()
            var s = rowIndex * 17
            teamSynergy[s++] = (size / 5.0).toFloat()
            teamSynergy[s++] = (t1 / 5.0).toFloat()
            teamSynergy[s++] = (t2 / 5.0).toFloat()
            teamSynergy[s++] = (t3 / 5.0).toFloat()
            teamSynergy[s++] = (t4 / 5.0).toFloat()
            teamSynergy[s++] = (t5 / 5.0).toFloat()
            teamSynergy[s++] = (most / 5.0).toFloat()
            teamSynergy[s++] = TALENT_MOST_BONUS[most].toFloat()
            teamSynergy[s++] = if (most == 5) 1f else 0f
            teamSynergy[s++] = (phys / denom).toFloat()
            teamSynergy[s++] = (mag / denom).toFloat()
            teamSynergy[s++] = (if (size >= 2) (widths[1].toDouble() - widths[0]) / 1000.0 else 0.0).toFloat()
            teamSynergy[s++] = ((front?.defense ?: 0.0) / 1000.0 * context.relicPdefSum).toFloat()
            teamSynergy[s++] = ((front?.magicDefense ?: 0.0) / 1000.0 * context.relicMdefSum).toFloat()
            teamSynergy[s++] = context.relicGoldTerm.toFloat()
            teamSynergy[s++] = context.relicOwnedTerm.toFloat()
            teamSynergy[s] = context.relicAmpSum.toFloat()
        }
    }

    private fun contextFeatures(context: BattleValueContext, roster: List<Int>): ContextFeatures {
        val catalogWave = catalog.quests[context.questId]
        val wave = context.enemyIds ?: catalogWave ?: if (catalog.schemaVersion == 2 && context.questId == BattleExam.UNRECOGNIZED_QUEST) {
            emptyList()
        } else throw IllegalArgumentException("Unknown quest ${context.questId} in battle catalog")
        require(catalogWave == null || wave == catalogWave) { "Observed wave differs from catalog" }
        val enemies = wave.pad(5)
        val relicIds = context.relicIds.toList()
        val relics = relicIds.pad(relicLength)
        val combatCount = context.combatOwnedUnits.size
        val combatOwnedNorm = minOf(combatCount, 25) / 25.0
        val gold = (context.alphaRupee ?: 0).coerceIn(0, BATTLE_MODEL_GOLD_CAP).toDouble() / BATTLE_MODEL_GOLD_CAP
        val headcountOwnedNorm = minOf(context.effectiveTotalJoinedUnitCount, 25) / 25.0
        val stacks = context.markStacks.pad(5)
        val roleCounts = IntArray(9)
        val talentCounts = IntArray(6)
        for (unit in context.combatOwnedUnits) {
            val catalogUnit = catalog.units[unit.unitId]
            val role = if (unit.roleId == 0) catalogUnit?.role ?: 0 else unit.roleId
            val talent = if (unit.talentId == 0) catalogUnit?.talent ?: 0 else unit.talentId
            if (role in roleCounts.indices) roleCounts[role]++
            if (talent in talentCounts.indices) talentCounts[talent]++
        }
        val global = buildList {
            addAll(stacks.map { it / 15.0 })
            for (threshold in listOf(4, 9, 15)) addAll(stacks.map { (it >= threshold).numeric() })
            add(combatOwnedNorm)
            add(combatCount / 60.0)
            addAll(roleCounts.drop(1).map { it / 20.0 })
            addAll(talentCounts.drop(1).map { it / 20.0 })
            add(gold)
            add((context.alphaRupee != null).numeric())
            add(context.difficulty.toDouble() / maxOf(1, catalog.maxDifficulty))
            add(context.area.toDouble() / maxOf(1, catalog.maxArea))
            add(relicIds.isEmpty().numeric())
            add(context.reviveAvailable.numeric())
        }
        val enemyDim = catalog.enemyFeatureNames.size
        val unitDim = catalog.unitFeatureNames.size
        val inputs = buildMap {
            put("quest_idx", indices(listOf(catalog.questIndex[context.questId] ?: 0), scalar = true))
            put("area_idx", indices(listOf(maxOf(0, context.area)), scalar = true))
            put("difficulty_idx", indices(listOf(maxOf(0, context.difficulty)), scalar = true))
            put("enemy_ids", indices(enemies.map { catalog.enemyIndex[it] ?: 0 }))
            put("enemy_mask", mask(enemies))
            put("enemy_feats", floats(enemies.flatMap { catalog.enemies[it] ?: List(enemyDim) { 0.0 } }, 5, enemyDim))
            put("roster_unit_ids", indices(roster.map { catalog.unitIndex[it] ?: 0 }))
            put("roster_mask", mask(roster))
            put("roster_unit_feats", floats(roster.flatMap { catalog.units[it]?.features ?: List(unitDim) { 0.0 } }, rosterLength, unitDim))
            put("relic_ids", indices(relics.map { catalog.relicIndex[it] ?: 0 }))
            put("relic_mask", mask(relics))
            put("global_feats", floats(global, global.size))
            if (relicFeatDim > 0) {
                val zero = List(relicFeatDim) { 0.0 }
                put("relic_feats", floats(
                    relics.flatMap { catalog.relics[it]?.features?.takeIf { row -> row.isNotEmpty() } ?: zero },
                    relicLength, relicFeatDim,
                ))
            }
        }
        val rosterPositions = buildMap {
            roster.forEachIndexed { index, id -> if (id != 0) put(id, index) }
        }
        var relicPdefSum = 0.0
        var relicMdefSum = 0.0
        var relicGoldCount = 0
        var relicOwnedCount = 0
        var relicAmpSum = 0.0
        for (id in relicIds) {
            val r = catalog.relics[id] ?: continue
            relicPdefSum += r.pdef
            relicMdefSum += r.mdef
            if (r.gold) relicGoldCount++
            if (r.owned) relicOwnedCount++
            relicAmpSum += r.amp
        }
        return ContextFeatures(
            inputs, rosterPositions, relicIds, gold, combatOwnedNorm,
            relicPdefSum = relicPdefSum,
            relicMdefSum = relicMdefSum,
            relicGoldTerm = gold * relicGoldCount,
            relicOwnedTerm = headcountOwnedNorm * relicOwnedCount,
            relicAmpSum = relicAmpSum,
        )
    }

    private fun teamFeatures(context: ContextFeatures, team: List<Int>): Map<String, BattleFeature> {
        val slots = team.pad(5)
        val matrix = buildList {
            for (i in slots.indices) for (j in slots.indices) {
                if (i < team.size && j < team.size) {
                    val diff = width(slots[j]).toDouble() - width(slots[i])
                    add(diff / 1000.0)
                    add((abs(diff) <= 300).numeric())
                    add((abs(diff) <= 400).numeric())
                } else addAll(listOf(0.0, 0.0, 0.0))
            }
        }
        val synergy = synergy(team, context.relicIds, context.gold, context.relicOwnedTerm)
        return mapOf(
            "team_roster_pos" to indices(slots.map { id -> if (id == 0) 0 else context.rosterPosByUnitId.getValue(id) }),
            "team_slot_mask" to mask(slots),
            "team_pos_matrix" to floats(matrix, 5, 5, 3),
            "team_synergy" to floats(synergy, synergy.size),
        )
    }

    private fun synergy(team: List<Int>, relicIds: List<Int>, gold: Double, relicOwnedTerm: Double): List<Double> {
        val units = team.mapNotNull(catalog.units::get)
        val talents = (1..5).map { id -> units.count { it.talent == id } }
        val most = talents.max()
        val front = team.firstOrNull()?.let(catalog.units::get)
        val relics = relicIds.mapNotNull(catalog.relics::get)
        return buildList {
            add(team.size / 5.0)
            addAll(talents.map { it / 5.0 })
            add(most / 5.0)
            add(listOf(0.0, 0.0, 0.08, 0.16, 0.25, 0.75)[most])
            add((most == 5).numeric())
            add(units.count { it.attackType == 1 || it.features[1] > 0.5 }.toDouble() / maxOf(1, team.size))
            add(units.count { it.attackType == 2 || it.features[2] > 0.5 }.toDouble() / maxOf(1, team.size))
            add(if (team.size >= 2) (width(team[1]).toDouble() - width(team[0])) / 1000.0 else 0.0)
            add((front?.defense ?: 0.0) / 1000.0 * relics.sumOf { it.pdef })
            add((front?.magicDefense ?: 0.0) / 1000.0 * relics.sumOf { it.mdef })
            add(gold * relics.count { it.gold })
            add(relicOwnedTerm)
            add(relics.sumOf { it.amp })
        }
    }

    private companion object {
        val TALENT_MOST_BONUS = doubleArrayOf(0.0, 0.0, 0.08, 0.16, 0.25, 0.75)
    }
}
