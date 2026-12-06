package com.landosol.toolbox.labyrinth

import org.junit.Assert.*
import org.junit.Test

class LabyrinthGlobalRulesTest {
    @Test fun `defaults match strategy settings defaults and helpers agree`() {
        val defaults = LabyrinthGlobalRules()
        val strategyDefaults = LabyrinthStrategySettings()
        assertEquals(LabyrinthBossTeamMode.SINGLE_TEAM, defaults.bossTeamMode)
        assertEquals(0, defaults.singleBossRetryCountBeforeMulti)
        assertEquals(3, defaults.refreshFromArea)
        assertEquals(LabyrinthSpecialEquipmentMode.OFF, defaults.specialEquipmentMode)
        assertEquals(setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS), defaults.specialEquipmentKinds)
        assertEquals(strategyDefaults.extractGlobalRules(), defaults)
        assertEquals(strategyDefaults.shopPlanningPolicy(), defaults.shopPlanningPolicy())
        assertEquals(strategyDefaults.configuredEventChoiceOverrides(), defaults.configuredEventChoiceOverrides())
        assertEquals(strategyDefaults.effectiveEventChoiceOverrides(), defaults.effectiveEventChoiceOverrides())
        LabyrinthCombatKind.entries.forEach { kind ->
            assertEquals(strategyDefaults.autoEquipsSpecialEquipment(kind), defaults.autoEquipsSpecialEquipment(kind))
        }
        assertNull(defaults.validationError())
    }

    @Test fun `validation rejects invalid global bounds and empty auto-equip kinds`() {
        val emptyEquip = LabyrinthGlobalRules(
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
            specialEquipmentKinds = emptySet(),
        )
        assertEquals(LabyrinthStrategySettings.SPECIAL_EQUIPMENT_EMPTY_KINDS_ERROR, emptyEquip.validationError())
        assertFalse(emptyEquip.canSaveDraft(LabyrinthGlobalRules(), saving = false))

        listOf(0, 299, 400, 600).forEach { interval ->
            assertNotNull("interval=$interval", LabyrinthGlobalRules(responseIntervalMillis = interval).validationError())
        }
        listOf(-1, 11).forEach { retries ->
            assertNotNull("retries=$retries", LabyrinthGlobalRules(singleBossRetryCountBeforeMulti = retries).validationError())
        }
        listOf(0, 6).forEach { area ->
            assertNotNull("area=$area", LabyrinthGlobalRules(refreshFromArea = area).validationError())
        }
        assertNotNull(LabyrinthGlobalRules(openingRosters = mapOf(999 to listOf(listOf("100101"), listOf("100201"), listOf("100301")))).openingRosterError())
        assertNotNull(LabyrinthGlobalRules(openingRosters = mapOf(1 to listOf(emptyList(), listOf("100201"), listOf("100301")))).validationError())
        assertNotNull(LabyrinthGlobalRules(eventChoiceOverrides = mapOf("" to "choice")).validationError())
        assertNotNull(LabyrinthGlobalRules(eventChoiceOverrides = mapOf("event" to "  ")).validationError())

        val valid = LabyrinthGlobalRules(
            bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
            singleBossRetryCountBeforeMulti = 4,
            refreshFromArea = 3,
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
            specialEquipmentKinds = setOf(LabyrinthCombatKind.BOSS),
            responseIntervalMillis = RESPONSE_INTERVAL_STANDARD,
        )
        assertNull(valid.validationError())
        assertTrue(valid.autoEquipsSpecialEquipment(LabyrinthCombatKind.BOSS))
        assertFalse(valid.autoEquipsSpecialEquipment(LabyrinthCombatKind.NORMAL))
        assertTrue(valid.canSaveDraft(LabyrinthGlobalRules(), saving = false))
        assertFalse(valid.canSaveDraft(valid, saving = false))
        assertFalse(valid.canSaveDraft(LabyrinthGlobalRules(), saving = true))
    }

    @Test fun `event customization switch controls effective overrides without losing saved choices`() {
        val card = LabyrinthCustomEventCatalog.cards.first { it.choices.any { c -> c.slot != it.defaultSlot } }
        val nonDefault = card.choices.first { it.slot != card.defaultSlot }
        val disabled = LabyrinthGlobalRules(
            eventCustomizationEnabled = false,
            eventChoiceOverrides = mapOf(card.runtimeName to nonDefault.runtimeName),
        )
        assertEquals(nonDefault.runtimeName, disabled.configuredEventChoiceOverrides()[card.runtimeName])
        assertTrue(disabled.effectiveEventChoiceOverrides().isEmpty())

        val enabled = disabled.copy(eventCustomizationEnabled = true)
        assertEquals(nonDefault.runtimeName, enabled.effectiveEventChoiceOverrides()[card.runtimeName])
    }

    @Test fun `composition merges normal rules and global rules without cross-contamination`() {
        val card = LabyrinthCustomEventCatalog.cards.first()
        val normal = LabyrinthStrategySettings(
            playerWeight = 33,
            damageWeight = 60,
            survivalWeight = 15,
            functionWeight = 10,
            formationWeight = 5,
            cohesionWeight = 10,
            attributePairingBonusEnabled = false,
            duplicateRolePenalty = 12,
            mixedDamagePenalty = 22,
            effectiveCharacterSystemBonus = 14,
            secondTeamWeight = 45,
            thirdTeamWeight = 15,
            preferPureBossDamageSystem = false,
            baselineLastArea = 2,
            baselineTarget = 3,
            debuffPivotMinimum = 10,
            debuffPivotTolerance = 1,
            normalWinRate = 85,
            extremeWinRate = 55,
            personalRoleScores = mapOf("100101" to 91),
            relicMarkPriority = listOf(LabyrinthRelicMark.CRITICAL, LabyrinthRelicMark.DEBUFF),
        ).withFrontlineSurvivalMode(LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE)

        val global = LabyrinthGlobalRules(
            openingRosters = mapOf(1 to listOf(listOf("100101"), listOf("100201"), listOf("100301"))),
            bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
            singleBossFallbackToMultiAfterThreeFailures = false,
            singleBossRetryCountBeforeMulti = 5,
            normalBattleSkipTeamSelectionEnabled = true,
            rerollAfterThreeBattleFailures = false,
            buyRelics = false,
            refreshShop = false,
            refreshFromArea = 2,
            eventCustomizationEnabled = true,
            eventChoiceOverrides = LabyrinthStrategySettings.DEFAULT_EVENT_CHOICE_OVERRIDES +
                (card.runtimeName to card.choices.last().runtimeName),
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
            specialEquipmentKinds = setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS),
            responseIntervalMillis = RESPONSE_INTERVAL_STANDARD,
        )

        val composed = normal.withGlobalRules(global)
        assertEquals(global, composed.extractGlobalRules())
        assertEquals(33, composed.playerWeight)
        assertEquals(60, composed.damageWeight)
        assertFalse(composed.attributePairingBonusEnabled)
        assertEquals(12, composed.duplicateRolePenalty)
        assertEquals(22, composed.mixedDamagePenalty)
        assertEquals(14, composed.effectiveCharacterSystemBonus)
        assertEquals(45, composed.secondTeamWeight)
        assertEquals(15, composed.thirdTeamWeight)
        assertEquals(LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE, composed.effectiveFrontlineSurvivalMode)
        assertFalse(composed.preferPureBossDamageSystem)
        assertEquals(2, composed.baselineLastArea)
        assertEquals(3, composed.baselineTarget)
        assertEquals(10, composed.debuffPivotMinimum)
        assertEquals(1, composed.debuffPivotTolerance)
        assertEquals(85, composed.normalWinRate)
        assertEquals(55, composed.extremeWinRate)
        assertEquals(mapOf("100101" to 91), composed.personalRoleScores)
        assertEquals(listOf(LabyrinthRelicMark.CRITICAL, LabyrinthRelicMark.DEBUFF), composed.relicMarkPriority)

        assertEquals(normal, composed.withNormalRulesOnly())
        assertEquals(LabyrinthGlobalRules(), composed.withNormalRulesOnly().extractGlobalRules())
    }

    @Test fun `share import with preserveGlobalRules isolates local global rules and omits global diffs`() {
        val card = LabyrinthCustomEventCatalog.cards.first { it.choices.any { c -> c.slot != it.defaultSlot } }
        val nonDefault = card.choices.first { it.slot != card.defaultSlot }
        val localGlobal = LabyrinthGlobalRules(
            openingRosters = mapOf(1 to listOf(listOf("100101"), listOf("100201"), listOf("100301"))),
            bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
            singleBossFallbackToMultiAfterThreeFailures = false,
            singleBossRetryCountBeforeMulti = 4,
            normalBattleSkipTeamSelectionEnabled = true,
            rerollAfterThreeBattleFailures = false,
            buyRelics = false,
            refreshShop = false,
            refreshFromArea = 2,
            eventCustomizationEnabled = true,
            eventChoiceOverrides = LabyrinthStrategySettings.DEFAULT_EVENT_CHOICE_OVERRIDES +
                (card.runtimeName to nonDefault.runtimeName),
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
            specialEquipmentKinds = setOf(LabyrinthCombatKind.BOSS),
            responseIntervalMillis = RESPONSE_INTERVAL_STANDARD,
        )
        val localStrategy = LabyrinthStrategySettings(playerWeight = 70, personalRoleScores = mapOf("100101" to 60))
            .withGlobalRules(localGlobal)
        val localValues = LabyrinthConfigurationValues(localStrategy)

        val incomingStrategy = LabyrinthStrategySettings(
            playerWeight = 42,
            damageWeight = 65,
            openingRosters = mapOf(2 to listOf(listOf("999001"), listOf("100201"), listOf("100301"))),
            bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM,
            buyRelics = true,
            refreshShop = true,
            refreshFromArea = 5,
            eventCustomizationEnabled = false,
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.OFF,
            responseIntervalMillis = RESPONSE_INTERVAL_FAST,
        ).withFrontlineSurvivalMode(LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE)

        val incoming = LabyrinthSharedConfiguration(
            appVersion = "test",
            exportedAtMillis = 1L,
            strategy = incomingStrategy,
            personalScores = mapOf("100201" to 88, "999002" to 75),
        )

        val replaced = incoming.replacement(
            current = localValues,
            selected = setOf(LabyrinthConfigModule.STRATEGY),
            targetAccountId = null,
            confirmEmptyScores = false,
            preserveGlobalRules = true,
        )
        assertEquals(42, replaced.strategy.playerWeight)
        assertEquals(65, replaced.strategy.damageWeight)
        assertEquals(LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE, replaced.strategy.effectiveFrontlineSurvivalMode)
        assertEquals(localStrategy.personalRoleScores, replaced.strategy.personalRoleScores)
        assertEquals(localGlobal, replaced.strategy.extractGlobalRules())

        val summary = LabyrinthConfigImportPlan(
            configuration = incoming,
            selected = setOf(LabyrinthConfigModule.STRATEGY),
            targetAccountId = null,
            expected = localValues,
            preserveGlobalRules = true,
        ).changeSummary()
        assertTrue(summary.any { "玩家评分占比" in it && "42%" in it })
        assertTrue(summary.any { "前排生存门槛" in it && "非常激进" in it })
        listOf("Boss 编组模式", "特别装备模式", "商店购买遗物", "商店刷新", "响应速度", "开局角色", "事件自定义开关").forEach { label ->
            assertFalse("Global field '$label' must not appear in normal-only import preview: $summary", summary.any { label in it })
        }

        // Unknown role IDs ignore unimported openingRosters when includeGlobalRules = false, but retain personalScores.
        assertEquals(setOf("999002"), incoming.unknownRoleIds(setOf("100201"), includeGlobalRules = false))
        assertEquals(setOf("999001", "999002", "100301"), incoming.unknownRoleIds(setOf("100201"), includeGlobalRules = true))
    }
}
