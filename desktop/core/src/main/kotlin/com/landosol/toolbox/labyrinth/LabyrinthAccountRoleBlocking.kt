package com.landosol.toolbox.labyrinth

import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
enum class AccountUnitUniqueEquipStatus { NOT_APPLICABLE, LOCKED, EQUIPPED, UNKNOWN }

@Serializable
data class AccountOwnedUnitSummary(
    val characterId: String,
    val level: Int? = null,
    val promotionLevel: Int? = null,
    val rarity: Int? = null,
    val uniqueEquip1Status: AccountUnitUniqueEquipStatus = AccountUnitUniqueEquipStatus.UNKNOWN,
    val uniqueEquip1Level: Int? = null,
    val uniqueEquip1Rank: Int? = null,
    val uniqueEquip2Status: AccountUnitUniqueEquipStatus = AccountUnitUniqueEquipStatus.UNKNOWN,
    val uniqueEquip2Level: Int? = null,
    val uniqueEquip2Rank: Int? = null,
)

@Serializable
enum class AccountRosterSyncStatus { SYNCED, ABSENT, EMPTY_OR_MALFORMED, REQUEST_FAILED }

@Serializable
data class AccountRosterSummary(
    val schemaVersion: Int = 1,
    val syncedAtEpochMs: Long = 0L,
    val viewerId: Long? = null,
    val complete: Boolean = false,
    val ownedUnits: Map<String, AccountOwnedUnitSummary> = emptyMap(),
    val unknownUnitCount: Int = 0,
    val malformedEntryCount: Int = 0,
)

@Serializable
data class AccountRosterSyncResult(
    val status: AccountRosterSyncStatus,
    val summary: AccountRosterSummary? = null,
    val message: String? = null,
) {
    val isComplete: Boolean get() = status == AccountRosterSyncStatus.SYNCED && summary?.complete == true
}

@Serializable
enum class AccountRoleManualOverride { FOLLOW_AUTO, FORCE_BLOCK, FORCE_ALLOW }

@Serializable
data class AccountRoleAutoBlockThresholds(
    val blockUnownedRental: Boolean = false,
    val minLevel: Int? = null,
    val minRank: Int? = null,
    val minRarity: Int? = null,
    val requireUniqueEquip1: Boolean = false,
    val minUniqueEquip1Level: Int? = null,
    val requireUniqueEquip2: Boolean = false,
    val minUniqueEquip2Level: Int? = null,
) {
    val hasAnyRuleEnabled: Boolean
        get() = blockUnownedRental || minLevel != null || minRank != null || minRarity != null ||
            requireUniqueEquip1 || minUniqueEquip1Level != null || requireUniqueEquip2 || minUniqueEquip2Level != null
}

@Serializable
enum class AccountRoleAutoBlockReason {
    UNOWNED_RENTAL,
    LEVEL_BELOW_MIN,
    RANK_BELOW_MIN,
    RARITY_BELOW_MIN,
    MISSING_UNIQUE_EQUIP_1,
    UNIQUE_EQUIP_1_LEVEL_BELOW_MIN,
    MISSING_UNIQUE_EQUIP_2,
    UNIQUE_EQUIP_2_LEVEL_BELOW_MIN,
}

@Serializable
enum class AccountRoleNpcTemplateHint {
    LEVEL_BELOW_NPC_TEMPLATE,
    RANK_BELOW_NPC_TEMPLATE,
    RARITY_BELOW_NPC_TEMPLATE,
    MISSING_UNIQUE_EQUIP_1_VS_NPC_TEMPLATE,
    UNIQUE_EQUIP_1_LEVEL_BELOW_NPC_TEMPLATE,
    MISSING_UNIQUE_EQUIP_2_VS_NPC_TEMPLATE,
    UNIQUE_EQUIP_2_LEVEL_BELOW_NPC_TEMPLATE,
}

@Serializable
data class AccountRoleBlockingDetail(
    val characterId: String,
    val catalogUnit: LabyrinthNpcCatalogUnit?,
    val owned: Boolean?,
    val investment: AccountOwnedUnitSummary?,
    val autoReasons: Set<AccountRoleAutoBlockReason>,
    val npcTemplateHints: Set<AccountRoleNpcTemplateHint>,
    val manualOverride: AccountRoleManualOverride,
    val effectiveBlocked: Boolean,
)

@Serializable
data class AccountRoleBlockingEvaluation(
    val detailsByCharacterId: Map<String, AccountRoleBlockingDetail>,
    val autoBlockedCharacterIds: Set<String>,
    val effectiveBlockedCharacterIds: Set<String>,
)

@Serializable
data class LabyrinthAccountBlockPolicy(
    val accountId: Long? = null,
    val revision: Long = 0L,
    val blockedCharacterIds: Set<String> = emptySet(),
) {
    @Transient
    private val canonicalBlockedIds = blockedCharacterIds.mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId)

    @Transient
    val fingerprint: String = if (canonicalBlockedIds.isEmpty()) {
        "empty"
    } else {
        val bytes = canonicalBlockedIds.joinToString(",").encodeToByteArray()
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    fun isBlocked(characterId: String): Boolean = canonicalLabyrinthRoleId(characterId) in canonicalBlockedIds

    companion object {
        val EMPTY = LabyrinthAccountBlockPolicy()

        fun from(accountId: Long?, revision: Long, blockedCharacterIds: Collection<String>): LabyrinthAccountBlockPolicy =
            LabyrinthAccountBlockPolicy(accountId, revision, blockedCharacterIds.mapTo(linkedSetOf(), ::canonicalLabyrinthRoleId))
    }
}

data class NormalizedLabyrinthUnitId(
    val canonicalCharacterId: String,
    val rawCharacterId: String,
    val isDirectCanonical: Boolean,
)

internal fun rawLabyrinthCharacterId(rawUnitId: Long): String? {
    if (rawUnitId !in 100_001L..999_999L || rawUnitId % 100L != 1L || rawUnitId == 100_001L) return null
    return (rawUnitId / 100L).toString()
}

fun normalizeLabyrinthUnitId(
    rawUnitId: Long,
    knownCanonicalCharacterIds: Set<String>,
): NormalizedLabyrinthUnitId? {
    val rawCharacterId = rawLabyrinthCharacterId(rawUnitId) ?: return null
    val characterId = canonicalLabyrinthRoleId(rawCharacterId)
    if (characterId !in knownCanonicalCharacterIds) return null
    return NormalizedLabyrinthUnitId(characterId, rawCharacterId, characterId == rawCharacterId)
}

fun parseLoadIndexAccountRoster(
    loadData: Map<Any?, Any?>,
    catalog: LabyrinthNpcCatalog = LabyrinthNpcCatalogLoader.loadBundled(),
    viewerId: Long? = null,
    syncedAtEpochMs: Long = 0L,
): AccountRosterSyncResult {
    if (!loadData.containsKey("unit_list")) return AccountRosterSyncResult(AccountRosterSyncStatus.ABSENT)
    val unitList = loadData["unit_list"] as? List<*>
    if (unitList.isNullOrEmpty()) return AccountRosterSyncResult(
        AccountRosterSyncStatus.EMPTY_OR_MALFORMED,
        message = "角色列表为空或格式无效",
    )

    var unknownUnitCount = 0
    var malformedEntryCount = 0
    val candidates = mutableMapOf<String, MutableList<RosterCandidate>>()
    for (item in unitList) {
        val entry = item as? Map<*, *>
        val rawUnitId = entry?.get("id").asRosterLong()
        if (entry == null || rawUnitId == null) {
            malformedEntryCount++
            continue
        }
        val normalized = normalizeLabyrinthUnitId(rawUnitId, catalog.canonicalCharacterIds)
        if (normalized == null) {
            unknownUnitCount++
            continue
        }
        val unit = catalog.unitsByCharacterId.getValue(normalized.canonicalCharacterId)
        candidates.getOrPut(unit.characterId) { mutableListOf() }
            .add(RosterCandidate(normalized.isDirectCanonical, parseOwnedUnit(entry, unit)))
    }
    if (candidates.isEmpty()) return AccountRosterSyncResult(
        AccountRosterSyncStatus.EMPTY_OR_MALFORMED,
        message = "角色列表没有可识别的记录",
    )

    val ownedUnits = candidates.mapValues { (_, units) ->
        val directUnits = units.filter { it.isDirectCanonical }
        directUnits.ifEmpty { units }.map { it.investment }.reduce(::mergeOwnedUnits)
    }
    return AccountRosterSyncResult(
        AccountRosterSyncStatus.SYNCED,
        AccountRosterSummary(
            syncedAtEpochMs = syncedAtEpochMs,
            viewerId = viewerId,
            complete = malformedEntryCount == 0,
            ownedUnits = ownedUnits,
            unknownUnitCount = unknownUnitCount,
            malformedEntryCount = malformedEntryCount,
        ),
    )
}

private data class RosterCandidate(val isDirectCanonical: Boolean, val investment: AccountOwnedUnitSummary)

private data class RosterUniqueEquip(
    val status: AccountUnitUniqueEquipStatus,
    val level: Int? = null,
    val rank: Int? = null,
)

private fun parseOwnedUnit(entry: Map<*, *>, unit: LabyrinthNpcCatalogUnit): AccountOwnedUnitSummary {
    val slots = entry["unique_equip_slot"] as? List<*>
    val equip1 = parseUniqueEquip(slots, slotNumber = 1, applicable = unit.hasUniqueEquip1)
    val equip2 = parseUniqueEquip(slots, slotNumber = 2, applicable = unit.hasUniqueEquip2)
    return AccountOwnedUnitSummary(
        characterId = unit.characterId,
        level = entry["unit_level"].asRosterInt(),
        promotionLevel = entry["promotion_level"].asRosterInt(),
        rarity = entry["unit_rarity"].asRosterInt(),
        uniqueEquip1Status = equip1.status,
        uniqueEquip1Level = equip1.level,
        uniqueEquip1Rank = equip1.rank,
        uniqueEquip2Status = equip2.status,
        uniqueEquip2Level = equip2.level,
        uniqueEquip2Rank = equip2.rank,
    )
}

private fun parseUniqueEquip(slots: List<*>?, slotNumber: Int, applicable: Boolean): RosterUniqueEquip {
    val unknown = RosterUniqueEquip(AccountUnitUniqueEquipStatus.UNKNOWN)
    if (slots == null) return unknown
    var indexFallback: Map<*, *>? = null
    var explicitSlot: Map<*, *>? = null
    for ((index, item) in slots.withIndex()) {
        val slot = item as? Map<*, *> ?: continue
        if (slot["id"].asRosterLong()?.rem(10L) == slotNumber.toLong()) {
            explicitSlot = slot
            break
        }
        if (!slot.containsKey("id") && index == slotNumber - 1) indexFallback = slot
    }
    val slot = explicitSlot ?: indexFallback
        ?: return if (applicable) unknown else RosterUniqueEquip(AccountUnitUniqueEquipStatus.NOT_APPLICABLE)
    val equipped = when (val value = slot["is_slot"]) {
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        else -> null
    }
    return when (equipped) {
        true -> RosterUniqueEquip(
            AccountUnitUniqueEquipStatus.EQUIPPED,
            level = slot["enhancement_level"].asRosterInt(),
            rank = slot["rank"].asRosterInt(),
        )
        false -> RosterUniqueEquip(AccountUnitUniqueEquipStatus.LOCKED)
        null -> unknown
    }
}

private fun Any?.asRosterLong(): Long? = when (this) {
    is Byte, is Short, is Int, is Long -> (this as Number).toLong()
    is Number -> toString().toBigDecimalOrNull()?.let {
        try {
            it.longValueExact()
        } catch (_: ArithmeticException) {
            null
        }
    }
    is String -> toLongOrNull()
    else -> null
}

private fun Any?.asRosterInt(): Int? = asRosterLong()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

private fun mergeOwnedUnits(first: AccountOwnedUnitSummary, second: AccountOwnedUnitSummary): AccountOwnedUnitSummary {
    val equip1 = first.uniqueEquip1Status.agreeWith(second.uniqueEquip1Status) ?: AccountUnitUniqueEquipStatus.UNKNOWN
    val equip2 = first.uniqueEquip2Status.agreeWith(second.uniqueEquip2Status) ?: AccountUnitUniqueEquipStatus.UNKNOWN
    return first.copy(
        level = first.level.agreeWith(second.level),
        promotionLevel = first.promotionLevel.agreeWith(second.promotionLevel),
        rarity = first.rarity.agreeWith(second.rarity),
        uniqueEquip1Status = equip1,
        uniqueEquip1Level = first.uniqueEquip1Level.agreeWith(second.uniqueEquip1Level)
            .takeIf { equip1 == AccountUnitUniqueEquipStatus.EQUIPPED },
        uniqueEquip1Rank = first.uniqueEquip1Rank.agreeWith(second.uniqueEquip1Rank)
            .takeIf { equip1 == AccountUnitUniqueEquipStatus.EQUIPPED },
        uniqueEquip2Status = equip2,
        uniqueEquip2Level = first.uniqueEquip2Level.agreeWith(second.uniqueEquip2Level)
            .takeIf { equip2 == AccountUnitUniqueEquipStatus.EQUIPPED },
        uniqueEquip2Rank = first.uniqueEquip2Rank.agreeWith(second.uniqueEquip2Rank)
            .takeIf { equip2 == AccountUnitUniqueEquipStatus.EQUIPPED },
    )
}

private fun <T> T.agreeWith(other: T): T? = if (this == other) this else null

fun evaluateAccountRoleBlocking(
    catalog: LabyrinthNpcCatalog,
    rosterSummary: AccountRosterSummary?,
    thresholds: AccountRoleAutoBlockThresholds,
    manualOverrides: Map<String, AccountRoleManualOverride> = emptyMap(),
): AccountRoleBlockingEvaluation {
    val overrides = buildMap {
        for ((rawId, override) in manualOverrides) {
            val id = canonicalLabyrinthRoleId(rawId)
            if (rawId == id || id !in this) put(id, override)
        }
    }
    val ownedUnits = rosterSummary?.ownedUnits.orEmpty()
    val characterIds = catalog.canonicalCharacterIds + ownedUnits.keys + overrides.keys
    val autoBlocked = linkedSetOf<String>()
    val effectiveBlocked = linkedSetOf<String>()
    val details = characterIds.associateWith { id ->
        val unit = catalog.unitsByCharacterId[id]
        val investment = ownedUnits[id]
        val owned = when {
            investment != null -> true
            unit != null && rosterSummary?.complete == true -> false
            else -> null
        }
        val autoReasons = if (investment != null) {
            investment.autoBlockReasons(unit, thresholds)
        } else if (owned == false && thresholds.blockUnownedRental) {
            setOf(AccountRoleAutoBlockReason.UNOWNED_RENTAL)
        } else {
            emptySet()
        }
        val hints = unit?.let { catalog.enhanceTemplateFor(it)?.let { template -> investment?.npcHints(unit, template) } }
        val manual = overrides[id] ?: AccountRoleManualOverride.FOLLOW_AUTO
        val blocked = when (manual) {
            AccountRoleManualOverride.FORCE_BLOCK -> true
            AccountRoleManualOverride.FORCE_ALLOW -> false
            AccountRoleManualOverride.FOLLOW_AUTO -> autoReasons.isNotEmpty()
        }
        if (autoReasons.isNotEmpty()) autoBlocked.add(id)
        if (blocked) effectiveBlocked.add(id)
        AccountRoleBlockingDetail(id, unit, owned, investment, autoReasons, hints.orEmpty(), manual, blocked)
    }
    return AccountRoleBlockingEvaluation(details, autoBlocked, effectiveBlocked)
}

private fun AccountOwnedUnitSummary.autoBlockReasons(
    unit: LabyrinthNpcCatalogUnit?,
    thresholds: AccountRoleAutoBlockThresholds,
): Set<AccountRoleAutoBlockReason> = buildSet {
    if (level.isBelow(thresholds.minLevel)) add(AccountRoleAutoBlockReason.LEVEL_BELOW_MIN)
    if (promotionLevel.isBelow(thresholds.minRank)) add(AccountRoleAutoBlockReason.RANK_BELOW_MIN)
    if (rarity.isBelow(thresholds.minRarity)) add(AccountRoleAutoBlockReason.RARITY_BELOW_MIN)
    if (unit?.hasUniqueEquip1 == true) addUniqueEquipReasons(
        uniqueEquip1Status, uniqueEquip1Level, thresholds.requireUniqueEquip1, thresholds.minUniqueEquip1Level,
        AccountRoleAutoBlockReason.MISSING_UNIQUE_EQUIP_1, AccountRoleAutoBlockReason.UNIQUE_EQUIP_1_LEVEL_BELOW_MIN,
    )
    if (unit?.hasUniqueEquip2 == true) addUniqueEquipReasons(
        uniqueEquip2Status, uniqueEquip2Level, thresholds.requireUniqueEquip2, thresholds.minUniqueEquip2Level,
        AccountRoleAutoBlockReason.MISSING_UNIQUE_EQUIP_2, AccountRoleAutoBlockReason.UNIQUE_EQUIP_2_LEVEL_BELOW_MIN,
    )
}

private fun MutableSet<AccountRoleAutoBlockReason>.addUniqueEquipReasons(
    status: AccountUnitUniqueEquipStatus,
    level: Int?,
    required: Boolean,
    minimum: Int?,
    missing: AccountRoleAutoBlockReason,
    belowMinimum: AccountRoleAutoBlockReason,
) {
    when (status) {
        AccountUnitUniqueEquipStatus.LOCKED -> {
            if (required) add(missing)
            if (minimum != null) add(belowMinimum)
        }
        AccountUnitUniqueEquipStatus.EQUIPPED -> if (level.isBelow(minimum)) add(belowMinimum)
        AccountUnitUniqueEquipStatus.UNKNOWN, AccountUnitUniqueEquipStatus.NOT_APPLICABLE -> Unit
    }
}

private fun AccountOwnedUnitSummary.npcHints(
    unit: LabyrinthNpcCatalogUnit,
    template: LabyrinthNpcEnhanceTemplate,
): Set<AccountRoleNpcTemplateHint> = buildSet {
    if (level.isBelow(template.unitLevel)) add(AccountRoleNpcTemplateHint.LEVEL_BELOW_NPC_TEMPLATE)
    if (promotionLevel.isBelow(template.promotionLevel)) add(AccountRoleNpcTemplateHint.RANK_BELOW_NPC_TEMPLATE)
    if (rarity.isBelow(template.rarity)) add(AccountRoleNpcTemplateHint.RARITY_BELOW_NPC_TEMPLATE)
    if (unit.hasUniqueEquip1 && template.uniqueEquipmentLevel1 > 0) addUniqueEquipHint(
        uniqueEquip1Status, uniqueEquip1Level, template.uniqueEquipmentLevel1,
        AccountRoleNpcTemplateHint.MISSING_UNIQUE_EQUIP_1_VS_NPC_TEMPLATE,
        AccountRoleNpcTemplateHint.UNIQUE_EQUIP_1_LEVEL_BELOW_NPC_TEMPLATE,
    )
    if (unit.hasUniqueEquip2 && template.uniqueEquipmentLevel2 > 0) addUniqueEquipHint(
        uniqueEquip2Status, uniqueEquip2Level, template.uniqueEquipmentLevel2,
        AccountRoleNpcTemplateHint.MISSING_UNIQUE_EQUIP_2_VS_NPC_TEMPLATE,
        AccountRoleNpcTemplateHint.UNIQUE_EQUIP_2_LEVEL_BELOW_NPC_TEMPLATE,
    )
}

private fun MutableSet<AccountRoleNpcTemplateHint>.addUniqueEquipHint(
    status: AccountUnitUniqueEquipStatus,
    level: Int?,
    templateLevel: Int,
    missing: AccountRoleNpcTemplateHint,
    belowTemplate: AccountRoleNpcTemplateHint,
) {
    when (status) {
        AccountUnitUniqueEquipStatus.LOCKED -> add(missing)
        AccountUnitUniqueEquipStatus.EQUIPPED -> if (level.isBelow(templateLevel)) add(belowTemplate)
        AccountUnitUniqueEquipStatus.UNKNOWN, AccountUnitUniqueEquipStatus.NOT_APPLICABLE -> Unit
    }
}

private fun Int?.isBelow(minimum: Int?): Boolean = this != null && minimum != null && this < minimum
