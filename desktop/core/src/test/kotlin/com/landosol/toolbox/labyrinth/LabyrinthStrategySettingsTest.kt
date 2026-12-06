package com.landosol.toolbox.labyrinth

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LabyrinthStrategySettingsTest {
    @Test fun `defaults preserve current production scoring and choice rules`() {
        val original = productionDocument()
        assertEquals(original, LabyrinthStrategySettings().applyTo(original))
        assertEquals(LabyrinthBossTeamMode.SINGLE_TEAM, LabyrinthStrategySettings().bossTeamMode)
        assertTrue(LabyrinthStrategySettings().preferPureBossDamageSystem)
        assertTrue(LabyrinthStrategySettings().attributePairingBonusEnabled)
        assertTrue(LabyrinthStrategySettings().singleBossFallbackToMultiAfterThreeFailures)
        assertEquals(0, LabyrinthStrategySettings().singleBossRetryCountBeforeMulti)
        assertTrue(LabyrinthStrategySettings().rerollAfterThreeBattleFailures)
        assertEquals(15, LabyrinthStrategySettings().mixedDamagePenalty)
        assertEquals(8, LabyrinthStrategySettings().effectiveCharacterSystemBonus)
        assertEquals(setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS), LabyrinthStrategySettings().specialEquipmentKinds)
    }

    @Test fun `settings survive persistence round trip`() {
        val settings = LabyrinthStrategySettings(playerWeight = 45, secondTeamWeight = 80,
            bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM,
            preferPureBossDamageSystem = false,
            singleBossFallbackToMultiAfterThreeFailures = false,
            singleBossRetryCountBeforeMulti = 5,
            rerollAfterThreeBattleFailures = false,
            attributePairingBonusEnabled = false,
            mixedDamagePenalty = 21, effectiveCharacterSystemBonus = 6,
            baselineLastArea = 2, buyRelics = false, refreshShop = false, extremeWinRate = 30)
        assertEquals(settings, LabyrinthStrategySettingsCodec.decode(LabyrinthStrategySettingsCodec.encode(settings)))
    }

    @Test fun `legacy saved settings without boss mode default to single team with zero retries`() {
        val decoded = LabyrinthStrategySettingsCodec.decode("{\"playerWeight\":50}")
        assertEquals(LabyrinthBossTeamMode.SINGLE_TEAM, decoded.bossTeamMode)
        assertTrue(decoded.preferPureBossDamageSystem)
        assertTrue(decoded.attributePairingBonusEnabled)
        assertTrue(decoded.singleBossFallbackToMultiAfterThreeFailures)
        assertEquals(0, decoded.singleBossRetryCountBeforeMulti)
        assertTrue(decoded.rerollAfterThreeBattleFailures)
    }

    @Test fun `missing damaged and invalid saved settings fall back to defaults`() {
        listOf(null, "broken", "{\"playerWeight\":101}", "{\"baselineLastArea\":6}")
            .forEach { assertEquals(LabyrinthStrategySettings(), LabyrinthStrategySettingsCodec.decode(it)) }
    }

    @Test fun `system weights are normalized and safety rules are preserved`() {
        val original = productionDocument()
        val configured = LabyrinthStrategySettings(playerWeight = 20, damageWeight = 100,
            survivalWeight = 100, functionWeight = 0, formationWeight = 0, cohesionWeight = 0,
            secondTeamWeight = 65, thirdTeamWeight = 0).applyTo(original)
        assertEquals(0.2, configured.scoring.playerWeight, 0.00001)
        assertEquals(0.5, configured.scoring.systemDamageWeight, 0.00001)
        assertEquals(0.5, configured.scoring.systemSurvivalWeight, 0.00001)
        assertEquals(15.0, configured.scoring.battleMixedDamagePenalty, 0.00001)
        assertEquals(8.0, configured.scoring.encounterEffectiveCharacterBonus, 0.00001)
        assertEquals(listOf(1.0, 0.65, 0.0), configured.roleChoice.candidateTeamWeights)
        assertEquals(original.roleChoice.requireStrictProfiles, configured.roleChoice.requireStrictProfiles)
        assertSame(original.characters, configured.characters)
        assertEquals(original.scoring.attributeDamageBonus, configured.scoring.attributeDamageBonus)
        assertEquals(original.scoring.minimumReliableVanguard, configured.scoring.minimumReliableVanguard, 0.0)
    }

    @Test fun `attribute pairing switch removes only same-attribute damage tiers`() {
        val original = productionDocument()
        val configured = LabyrinthStrategySettings(attributePairingBonusEnabled = false).applyTo(original)
        assertEquals(original.scoring.attributeDamageBonus.keys, configured.scoring.attributeDamageBonus.keys)
        assertTrue(configured.scoring.attributeDamageBonus.values.all { it == 0.0 })
        assertEquals(original.scoring.playerWeight, configured.scoring.playerWeight, 0.0)
        assertEquals(original.scoring.battleMixedDamagePenalty, configured.scoring.battleMixedDamagePenalty, 0.0)
        assertEquals(original.scoring.encounterEffectiveCharacterBonus, configured.scoring.encounterEffectiveCharacterBonus, 0.0)
    }

    @Test fun `zero scoring draft survives recreation but cannot be persisted`() {
        val draft = LabyrinthStrategySettings(damageWeight = 0, survivalWeight = 0,
            functionWeight = 0, formationWeight = 0, cohesionWeight = 0)
        assertNotNull(draft.validationError())
        assertEquals(draft, LabyrinthStrategySettingsCodec.decodeDraft(LabyrinthStrategySettingsCodec.encodeDraft(draft)))
        assertThrows(IllegalArgumentException::class.java) { LabyrinthStrategySettingsCodec.encode(draft) }
    }

    @Test fun `all editable bounds reject invalid values`() {
        listOf(LabyrinthStrategySettings(duplicateRolePenalty = 31),
            LabyrinthStrategySettings(mixedDamagePenalty = 31),
            LabyrinthStrategySettings(effectiveCharacterSystemBonus = 31),
            LabyrinthStrategySettings(singleBossRetryCountBeforeMulti = 11),
            LabyrinthStrategySettings(singleBossRetryCountBeforeMulti = -1),
            LabyrinthStrategySettings(secondTeamWeight = -1), LabyrinthStrategySettings(baselineTarget = 0),
            LabyrinthStrategySettings(debuffPivotMinimum = 4), LabyrinthStrategySettings(debuffPivotTolerance = 6),
            LabyrinthStrategySettings(refreshFromArea = 0), LabyrinthStrategySettings(normalWinRate = 101))
            .forEach { assertNotNull(it.validationError()) }
    }

    @Test fun `response interval defaults to the fast tier and survives persistence`() {
        assertEquals(RESPONSE_INTERVAL_FAST, LabyrinthStrategySettings().responseIntervalMillis)
        // 旧配置没有该字段时必须落到当前行为，而不是上游 1.0.18 之前的 500。
        assertEquals(RESPONSE_INTERVAL_FAST,
            LabyrinthStrategySettingsCodec.decode("{\"playerWeight\":50}").responseIntervalMillis)
        listOf(RESPONSE_INTERVAL_FAST, RESPONSE_INTERVAL_STANDARD).forEach { interval ->
            val settings = LabyrinthStrategySettings(responseIntervalMillis = interval)
            assertNull(settings.validationError())
            assertEquals(settings,
                LabyrinthStrategySettingsCodec.decode(LabyrinthStrategySettingsCodec.encode(settings)))
        }
    }

    @Test fun `response intervals the capture cadence would swallow are rejected`() {
        // 采集固定 300 ms 一帧：任何 (300, 600] 之间的门槛都会丢掉 300 那一帧、只接受 600 那一帧，
        // 实际节拍仍是 600 ms。界面若显示 400/450 就会与真实节拍不符，所以在设置层直接拒绝。
        listOf(0, 299, 400, 450, 600, 900).forEach { interval ->
            assertNotNull(
                "responseIntervalMillis=$interval should be rejected",
                LabyrinthStrategySettings(responseIntervalMillis = interval).validationError(),
            )
        }
        assertEquals(RESPONSE_INTERVAL_FAST, DEFAULT_RESPONSE_INTERVAL_MILLIS)
    }

    @Test fun `battleModelStyle fromStoredName parses known values and falls back to balanced`() {
        assertEquals(LabyrinthBattleModelStyle.CONSERVATIVE, LabyrinthBattleModelStyle.fromStoredName("CONSERVATIVE"))
        assertEquals(LabyrinthBattleModelStyle.BALANCED, LabyrinthBattleModelStyle.fromStoredName("BALANCED"))
        assertEquals(LabyrinthBattleModelStyle.AGGRESSIVE, LabyrinthBattleModelStyle.fromStoredName("AGGRESSIVE"))
        assertEquals(LabyrinthBattleModelStyle.BALANCED, LabyrinthBattleModelStyle.fromStoredName(null))
        assertEquals(LabyrinthBattleModelStyle.BALANCED, LabyrinthBattleModelStyle.fromStoredName("UNKNOWN"))
    }

    private fun productionDocument(): LabyrinthRoleDecisionDocument {
        val file = File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-role-decision.json")
        return (LabyrinthRoleDecisionDataParser.parse(file.readText()) as LabyrinthRoleDecisionDataResult.Ready).runtime.document
    }
}
