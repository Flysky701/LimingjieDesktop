package com.landosol.toolbox.labyrinth

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.landosol.toolbox.core.AppContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LabyrinthAccountRoleBlockingTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val baseline = LabyrinthNpcCatalogLoader.loadBundled()

    @Test
    fun `bundled CN catalog has published units templates and unique equipment coverage`() {
        assertSame(baseline, LabyrinthNpcCatalogLoader.loadBundled())
        assertEquals(baseline, LabyrinthNpcCatalogLoader.loadBundled(AppContext(temporary.root)))
        assertEquals(1, baseline.schemaVersion)
        assertEquals("202612111840", baseline.sourceDbVersion)
        assertEquals(310, baseline.units.size)
        assertEquals(310, baseline.canonicalCharacterIds.size)
        assertEquals(setOf(1001, 1002), baseline.enhanceTemplatesById.keys)
        assertEquals(262, baseline.units.count { it.hasUniqueEquip1 })
        assertEquals(51, baseline.units.count { it.hasUniqueEquip2 })
        assertEquals(1001, baseline.enhanceTemplateFor("1183")?.enhanceId)
    }

    @Test
    fun `cleartext SQLite overlay reads the authoritative equipment table and validates unit IDs`() {
        val file = temporary.newFile("updated.sqlite")
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.execSQL(CREATE_ENHANCE_TABLE)
            connection.execSQL("INSERT INTO labyrinth_npc_unit_enhance_data VALUES (1001, 321, 35, 6, 40, 2)")
            connection.execSQL(CREATE_NPC_TABLE)
            connection.execSQL(
                """
                INSERT INTO labyrinth_npc_unit_data VALUES
                    (118301, 1001, '2027/1/1'), (100101, 1001, '2027/1/2'),
                    (100001, 1001, '2027/1/3'), (100102, 1001, '2027/1/4'),
                    (1000101, 1001, '2027/1/5'), (4295067397, 1001, '2027/1/6')
                """.trimIndent(),
            )
            connection.execSQL("CREATE TABLE unit_unique_equip (unit_id INTEGER, equip_slot INTEGER)")
            connection.execSQL("INSERT INTO unit_unique_equip VALUES (100101, 1)")
            connection.execSQL(CREATE_EQUIP_TABLE)
            connection.execSQL("INSERT INTO unit_unique_equipment VALUES (118301, 1), (100101, 2)")
        }
        val loader = LabyrinthNpcCatalogLoader
        assertSame(baseline, loader.loadWithOptionalSqliteOverlay(file, baseline.sourceDbVersion, onlyIfNewer = true))
        val updated = loader.loadWithOptionalSqliteOverlay(file, "202701010000", onlyIfNewer = true)

        assertEquals("202701010000", updated.sourceDbVersion)
        assertEquals(setOf("1001", "1807"), updated.canonicalCharacterIds)
        assertEquals(
            LabyrinthNpcCatalogUnit("1807", 118301, 1001, "2027/1/1", hasUniqueEquip1 = true, hasUniqueEquip2 = false),
            updated.unitsByCharacterId["1807"],
        )
        val other = updated.unitsByCharacterId.getValue("1001")
        assertFalse(other.hasUniqueEquip1)
        assertTrue(other.hasUniqueEquip2)
        assertEquals(LabyrinthNpcEnhanceTemplate(1001, 321, 35, 6, 40, 2), updated.enhanceTemplateFor(other))
    }

    @Test
    fun `absent invalid obfuscated and empty SQLite tables fall back to the baseline`() {
        val invalid = temporary.newFile("invalid.sqlite").apply { writeText("invalid SQLite fixture") }
        val obfuscated = temporary.newFile("obfuscated.sqlite")
        BundledSQLiteDriver().open(obfuscated.absolutePath).use { connection ->
            connection.execSQL(CREATE_ENHANCE_TABLE)
            connection.execSQL("INSERT INTO labyrinth_npc_unit_enhance_data VALUES (1001, 321, 35, 6, 40, 2)")
            connection.execSQL(CREATE_NPC_TABLE)
            connection.execSQL("INSERT INTO labyrinth_npc_unit_data VALUES (100101, 1001, '2027/1/1')")
            connection.execSQL(CREATE_EQUIP_TABLE.replace("unit_unique_equipment", "q100"))
            connection.execSQL("INSERT INTO q100 VALUES (100101, 1)")
        }
        val empty = temporary.newFile("empty.sqlite")
        BundledSQLiteDriver().open(empty.absolutePath).use { connection ->
            connection.execSQL(CREATE_ENHANCE_TABLE)
            connection.execSQL(CREATE_NPC_TABLE)
            connection.execSQL(CREATE_EQUIP_TABLE)
        }
        for (file in listOf(null, temporary.root.resolve("missing.sqlite"), invalid, obfuscated, empty)) {
            assertSame(baseline, LabyrinthNpcCatalogLoader.loadWithOptionalSqliteOverlay(file))
        }
    }

    @Test
    fun `normalization accepts non 10 IDs and duo aliases and counts numeric unknowns separately`() {
        val knownIds = baseline.canonicalCharacterIds
        assertEquals(NormalizedLabyrinthUnitId("1807", "1807", true), normalizeLabyrinthUnitId(180701, knownIds))
        assertEquals(NormalizedLabyrinthUnitId("1807", "1183", false), normalizeLabyrinthUnitId(118301, knownIds))
        for (id in listOf(100001L, 100102L, 300101L, 999901L, 10001L, 1_180_301L, -100101L)) {
            assertNull(normalizeLabyrinthUnitId(id, knownIds + "1000"))
        }
        val result = parse(
            mapOf("id" to "180701", "unit_level" to "250", "promotion_level" to 30L, "unit_rarity" to 5.0),
            mapOf("id" to 100001L), mapOf("id" to 100102L), mapOf("id" to 300101L), mapOf("id" to 999901L),
        )
        assertTrue(result.isComplete)
        val summary = checkNotNull(result.summary)
        assertEquals(4, summary.unknownUnitCount)
        assertEquals(0, summary.malformedEntryCount)
        val duo = summary.ownedUnits.getValue("1807")
        assertEquals(250, duo.level)
        assertEquals(30, duo.promotionLevel)
        assertEquals(5, duo.rarity)

        val partial = parse(mapOf("id" to 100101L), mapOf("unit_id" to 100301L), mapOf("id" to 100301.5), "invalid")
        assertEquals(AccountRosterSyncStatus.SYNCED, partial.status)
        assertFalse(partial.isComplete)
        assertEquals(3, partial.summary?.malformedEntryCount)
        assertEquals(AccountRosterSyncStatus.EMPTY_OR_MALFORMED, parse(mapOf("id" to 999901L)).status)
    }

    @Test
    fun `direct canonical records win over aliases while conflicts at equal priority retain ownership`() {
        val first = unitWithEquip(118301L, true, level = 30)
        val second = unitWithEquip(118401L, false, level = 40)
        val direct = unitWithEquip(180701L, true, level = 50)

        val bothAliases = checkNotNull(parse(first, second).summary).ownedUnits.getValue("1807")
        assertEquals(4, bothAliases.rarity)
        assertNull(bothAliases.level)
        assertEquals(AccountUnitUniqueEquipStatus.UNKNOWN, bothAliases.uniqueEquip1Status)
        assertNull(bothAliases.uniqueEquip1Level)
        assertNull(bothAliases.uniqueEquip1Rank)
        assertEquals(bothAliases, parse(second, first).summary?.ownedUnits?.get("1807"))

        val preferred = checkNotNull(parse(first, direct, second).summary).ownedUnits.getValue("1807")
        assertEquals(50, preferred.level)
        assertEquals(AccountUnitUniqueEquipStatus.EQUIPPED, preferred.uniqueEquip1Status)
        assertEquals(50, preferred.uniqueEquip1Level)

        val duplicated = checkNotNull(parse(direct, unitWithEquip(180701L, true, level = 60), first).summary)
            .ownedUnits.getValue("1807")
        assertNull(duplicated.level)
        assertEquals(AccountUnitUniqueEquipStatus.EQUIPPED, duplicated.uniqueEquip1Status)
        assertNull(duplicated.uniqueEquip1Level)
        assertEquals(2, duplicated.uniqueEquip1Rank)
    }

    @Test
    fun `equip status distinguishes unavailable unreported and positional slots`() {
        val summary = checkNotNull(parse(
            mapOf("id" to 106701L, "unique_equip_slot" to emptyList<Any>()),
            mapOf("id" to 106901L, "unique_equip_slot" to "not a list"),
            mapOf("id" to 100101L, "unique_equip_slot" to emptyList<Any>()),
            mapOf("id" to 100301L, "unique_equip_slot" to listOf(
                mapOf("is_slot" to 1L, "enhancement_level" to "30"),
                mapOf("is_slot" to false, "enhancement_level" to 8L, "rank" to 2L),
            )),
            mapOf("id" to 101101L, "unique_equip_slot" to listOf(
                mapOf("id" to null, "is_slot" to true),
                mapOf("id" to 1011012, "enhancement_level" to 8L, "rank" to 2L),
            )),
        ).summary).ownedUnits
        assertEquals(AccountUnitUniqueEquipStatus.NOT_APPLICABLE, summary["1067"]?.uniqueEquip1Status)
        assertEquals(AccountUnitUniqueEquipStatus.UNKNOWN, summary["1069"]?.uniqueEquip1Status)
        assertEquals(AccountUnitUniqueEquipStatus.UNKNOWN, summary["1069"]?.uniqueEquip2Status)
        assertEquals(AccountUnitUniqueEquipStatus.UNKNOWN, summary["1001"]?.uniqueEquip1Status)
        assertEquals(AccountUnitUniqueEquipStatus.NOT_APPLICABLE, summary["1001"]?.uniqueEquip2Status)
        val positional = summary.getValue("1003")
        assertEquals(AccountUnitUniqueEquipStatus.EQUIPPED, positional.uniqueEquip1Status)
        assertEquals(30, positional.uniqueEquip1Level)
        assertEquals(AccountUnitUniqueEquipStatus.LOCKED, positional.uniqueEquip2Status)
        assertNull(positional.uniqueEquip2Level)
        assertNull(positional.uniqueEquip2Rank)
        assertEquals(AccountUnitUniqueEquipStatus.UNKNOWN, summary["1011"]?.uniqueEquip1Status)
        assertEquals(AccountUnitUniqueEquipStatus.UNKNOWN, summary["1011"]?.uniqueEquip2Status)
    }

    @Test
    fun `unowned rental blocking requires a complete roster and stays within catalog units`() {
        val thresholds = AccountRoleAutoBlockThresholds(blockUnownedRental = true)
        val parsed = parse(mapOf("id" to 100101L), "malformed").summary

        for (summary in listOf(null, parsed)) {
            val result = evaluateAccountRoleBlocking(baseline, summary, thresholds)
            assertTrue(result.autoBlockedCharacterIds.isEmpty())
            assertNull(result.detailsByCharacterId.getValue("1003").owned)
        }
        val complete = parse(mapOf("id" to 100101L)).summary
        val result = evaluateAccountRoleBlocking(baseline, complete, thresholds)
        assertEquals(baseline.canonicalCharacterIds - "1001", result.autoBlockedCharacterIds)
        assertEquals(setOf(AccountRoleAutoBlockReason.UNOWNED_RENTAL), result.detailsByCharacterId["1003"]?.autoReasons)
        assertEquals(false, result.detailsByCharacterId["1003"]?.owned)
        assertTrue("1000" !in result.detailsByCharacterId)
    }

    @Test
    fun `threshold equality passes known deficits block and unknown or unavailable attributes skip rules`() {
        val thresholds = AccountRoleAutoBlockThresholds(
            minLevel = 100, minRank = 20, minRarity = 4,
            requireUniqueEquip1 = true, minUniqueEquip1Level = 30,
            requireUniqueEquip2 = true, minUniqueEquip2Level = 0,
        )
        val equipped = AccountOwnedUnitSummary(
            "1003", 100, 20, 4,
            AccountUnitUniqueEquipStatus.EQUIPPED, 30, uniqueEquip2Status = AccountUnitUniqueEquipStatus.EQUIPPED,
            uniqueEquip2Level = 0,
        )
        val deficient = equipped.copy(level = 99, promotionLevel = 19, rarity = 3, uniqueEquip1Level = 29)
        val unknown = AccountOwnedUnitSummary("1003", uniqueEquip1Status = AccountUnitUniqueEquipStatus.EQUIPPED)
        val unavailable = AccountOwnedUnitSummary(
            "1067", 100, 20, 4,
            uniqueEquip1Status = AccountUnitUniqueEquipStatus.LOCKED,
            uniqueEquip2Status = AccountUnitUniqueEquipStatus.LOCKED,
        )
        fun reasons(unit: AccountOwnedUnitSummary) =
            evaluateAccountRoleBlocking(baseline, roster(unit), thresholds).detailsByCharacterId.getValue(unit.characterId)
                .autoReasons

        assertTrue(reasons(equipped).isEmpty())
        assertTrue(reasons(unknown).isEmpty())
        assertTrue(reasons(unavailable).isEmpty())
        assertEquals(setOf(
            AccountRoleAutoBlockReason.LEVEL_BELOW_MIN, AccountRoleAutoBlockReason.RANK_BELOW_MIN,
            AccountRoleAutoBlockReason.RARITY_BELOW_MIN, AccountRoleAutoBlockReason.UNIQUE_EQUIP_1_LEVEL_BELOW_MIN,
        ), reasons(deficient))
        assertEquals(
            setOf(AccountRoleAutoBlockReason.MISSING_UNIQUE_EQUIP_1, AccountRoleAutoBlockReason.UNIQUE_EQUIP_1_LEVEL_BELOW_MIN),
            reasons(equipped.copy(uniqueEquip1Status = AccountUnitUniqueEquipStatus.LOCKED)),
        )
    }

    @Test
    fun `equipped UE2 at zero meets a zero threshold and locked UE2 fails it`() {
        fun reasons(isSlot: Boolean, minimum: Int): Set<AccountRoleAutoBlockReason> {
            val synced = parse(mapOf("id" to 100301L, "unique_equip_slot" to listOf(
                mapOf("id" to 1003012L, "is_slot" to isSlot, "enhancement_level" to 0L),
            )))
            val thresholds = AccountRoleAutoBlockThresholds(requireUniqueEquip2 = true, minUniqueEquip2Level = minimum)
            return evaluateAccountRoleBlocking(baseline, synced.summary, thresholds).detailsByCharacterId.getValue("1003")
                .autoReasons
        }
        assertTrue(reasons(true, 0).isEmpty())
        assertEquals(setOf(AccountRoleAutoBlockReason.UNIQUE_EQUIP_2_LEVEL_BELOW_MIN), reasons(true, 1))
        assertEquals(
            setOf(AccountRoleAutoBlockReason.MISSING_UNIQUE_EQUIP_2, AccountRoleAutoBlockReason.UNIQUE_EQUIP_2_LEVEL_BELOW_MIN),
            reasons(false, 0),
        )
    }

    @Test
    fun `NPC template hints are independent of effective blocking`() {
        val catalog = baseline.copy(enhanceTemplates = baseline.enhanceTemplates.map {
            it.copy(uniqueEquipmentLevel2 = 2)
        })
        val investment = AccountOwnedUnitSummary(
            "1003", 100, 20, 4, AccountUnitUniqueEquipStatus.LOCKED,
            uniqueEquip2Status = AccountUnitUniqueEquipStatus.EQUIPPED, uniqueEquip2Level = 0,
        )
        val thresholds = AccountRoleAutoBlockThresholds()
        val result = evaluateAccountRoleBlocking(catalog, roster(investment), thresholds)
        assertFalse(thresholds.hasAnyRuleEnabled)
        assertTrue(result.autoBlockedCharacterIds.isEmpty())
        assertTrue(result.effectiveBlockedCharacterIds.isEmpty())
        assertEquals(setOf(
            AccountRoleNpcTemplateHint.LEVEL_BELOW_NPC_TEMPLATE,
            AccountRoleNpcTemplateHint.RANK_BELOW_NPC_TEMPLATE,
            AccountRoleNpcTemplateHint.RARITY_BELOW_NPC_TEMPLATE,
            AccountRoleNpcTemplateHint.MISSING_UNIQUE_EQUIP_1_VS_NPC_TEMPLATE,
            AccountRoleNpcTemplateHint.UNIQUE_EQUIP_2_LEVEL_BELOW_NPC_TEMPLATE,
        ), result.detailsByCharacterId["1003"]?.npcTemplateHints)
    }

    @Test
    fun `manual overrides preserve reasons and policy fingerprint canonicalizes aliases`() {
        val roster = roster(AccountOwnedUnitSummary("1807", level = 10))
        val thresholds = AccountRoleAutoBlockThresholds(minLevel = 50)
        val result = evaluateAccountRoleBlocking(baseline, roster, thresholds, linkedMapOf(
            "1807" to AccountRoleManualOverride.FORCE_ALLOW,
            "1183" to AccountRoleManualOverride.FORCE_BLOCK,
        ))
        assertEquals(setOf("1807"), result.autoBlockedCharacterIds)
        assertEquals(setOf(AccountRoleAutoBlockReason.LEVEL_BELOW_MIN), result.detailsByCharacterId["1807"]?.autoReasons)
        assertTrue(result.effectiveBlockedCharacterIds.isEmpty())

        val manual = evaluateAccountRoleBlocking(baseline, null, thresholds, mapOf(
            "1184" to AccountRoleManualOverride.FORCE_BLOCK,
            "1999" to AccountRoleManualOverride.FORCE_BLOCK,
        ))
        assertEquals(setOf("1807", "1999"), manual.effectiveBlockedCharacterIds)
        assertNull(manual.detailsByCharacterId["1999"]?.owned)
        val policy = LabyrinthAccountBlockPolicy.from(5, 2, listOf("1183", "1999", "1807"))
        val equivalent = LabyrinthAccountBlockPolicy.from(1, 1, listOf("1999", "1184"))
        assertEquals(setOf("1807", "1999"), policy.blockedCharacterIds)
        assertTrue(policy.isBlocked("1184"))
        assertFalse(policy.isBlocked("1001"))
        assertEquals(policy.fingerprint, equivalent.fingerprint)
        assertTrue(policy.fingerprint.matches(Regex("[0-9a-f]{64}")))
        assertEquals("empty", LabyrinthAccountBlockPolicy.EMPTY.fingerprint)
    }

    @Test
    fun `roster thresholds and manual overrides round trip through JSON`() {
        val summary = parse(unitWithEquip(180701L, true, 30)).summary!!
        val thresholds = AccountRoleAutoBlockThresholds(minUniqueEquip2Level = 0, blockUnownedRental = true)
        val overrides = mapOf("1807" to AccountRoleManualOverride.FORCE_ALLOW, "1001" to AccountRoleManualOverride.FORCE_BLOCK)
        assertTrue(thresholds.hasAnyRuleEnabled)
        assertEquals(summary, Json.decodeFromString<AccountRosterSummary>(Json.encodeToString(summary)))
        assertEquals(thresholds, Json.decodeFromString<AccountRoleAutoBlockThresholds>(Json.encodeToString(thresholds)))
        assertEquals(overrides, Json.decodeFromString<Map<String, AccountRoleManualOverride>>(Json.encodeToString(overrides)))
    }

    private fun parse(vararg entries: Any?): AccountRosterSyncResult =
        parseLoadIndexAccountRoster(mapOf("unit_list" to entries.toList()), baseline)

    private fun roster(unit: AccountOwnedUnitSummary) =
        AccountRosterSummary(complete = true, ownedUnits = mapOf(unit.characterId to unit))

    private fun unitWithEquip(id: Long, equipped: Boolean, level: Int) = mapOf(
        "id" to id, "unit_level" to level, "unit_rarity" to 4L,
        "unique_equip_slot" to listOf(mapOf("is_slot" to equipped, "enhancement_level" to level, "rank" to 2L)),
    )

    private companion object {
        const val CREATE_ENHANCE_TABLE = "CREATE TABLE labyrinth_npc_unit_enhance_data " +
            "(enhance_id INTEGER, unit_level INTEGER, promotion_level INTEGER, rarity INTEGER, " +
            "unique_equipment_level_1 INTEGER, unique_equipment_level_2 INTEGER)"
        const val CREATE_NPC_TABLE =
            "CREATE TABLE labyrinth_npc_unit_data (unit_id INTEGER, enhance_id INTEGER, start_time TEXT)"
        const val CREATE_EQUIP_TABLE = "CREATE TABLE unit_unique_equipment (unit_id INTEGER, equip_slot INTEGER)"
    }
}
