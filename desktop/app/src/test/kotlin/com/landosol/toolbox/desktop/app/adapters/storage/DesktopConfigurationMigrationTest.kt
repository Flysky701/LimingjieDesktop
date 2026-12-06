package com.landosol.toolbox.desktop.app.adapters.storage

import com.landosol.toolbox.core.AppContext
import com.landosol.toolbox.desktop.app.control.ControlModelCodec
import com.landosol.toolbox.desktop.platform.*
import com.landosol.toolbox.labyrinth.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class DesktopConfigurationMigrationTest {
    @get:Rule val directory = TemporaryFolder()
    private val jsonWithDefaults = Json { encodeDefaults = true }

    @Test fun desktopAndUiMigrateLosslesslyAndAreNeverReimported() {
        val root = directory.root.toPath()
        val settings = Files.createDirectories(root.resolve("settings"))
        val environment = DesktopSettings("D:/中文/adb.exe", "emulator-5554", PreferredTouchMode.COMPATIBILITY,
            CloseBehavior.MINIMIZE, NetworkMode.DIRECT, 1550, 900, -12, 35, true, true, true, "D:/模型", true, "AGGRESSIVE")
        val desktopJson = Json.encodeToString(DesktopSettings.serializer(), environment)
        val uiJson = """{"theme":"DARK","largeText":true,"notifications":false,"sound":true,"originalRatings":true,
            "page":"Strategies","rightTab":"history","previewExpanded":true,"animationConfirmedVersion":"abc",
            "goals":[{"guildId":10,"count":3,"clears":false},{"guildId":2,"count":5}],"selectedTask":"REROLL"}"""
        val ui = DesktopPreferences(DesktopThemeMode.DARK, true, false, true, true, "Strategies", "history", true, "abc",
            listOf(DesktopGoal(10, 3, false), DesktopGoal(2, 5)), "REROLL")
        Files.writeString(settings.resolve("desktop.json"), desktopJson)
        Files.writeString(settings.resolve("ui.json"), uiJson)

        val app = AppConfigStore(root)
        assertEquals(AppConfig(environment, ui, true), app.state.value)
        assertEquals(desktopJson, Files.readString(settings.resolve("desktop.json")))
        assertEquals(uiJson, Files.readString(settings.resolve("ui.json")))
        val before = Files.readString(settings.resolve("app.json"))
        Files.writeString(settings.resolve("ui.json"), "invalid after migration")
        val reopened = AppConfigStore(root) { fail("unexpected recovery of $it") }
        assertEquals(app.state.value, reopened.state.value)
        assertEquals(before, Files.readString(settings.resolve("app.json")))
        DesktopSettingsStore(reopened).update { it.copy(windowX = 0) }
        DesktopPreferencesStore(reopened).update { it.copy(page = "Run") }
        assertEquals(AppConfig(environment.copy(windowX = 0), ui.copy(page = "Run"), true), AppConfigStore(root).state.value)
    }

    @Test fun corruptLegacyUiDoesNotDiscardEnvironmentOrDisableSharedTaskDefaults() {
        val root = directory.root.toPath()
        val settings = Files.createDirectories(root.resolve("settings"))
        Files.writeString(settings.resolve("desktop.json"), """{"adbPath":"kept"}""")
        Files.writeString(settings.resolve("ui.json"), "broken")
        val backups = mutableListOf<java.nio.file.Path>()
        val app = AppConfigStore(root, backups::add)
        assertEquals("broken", Files.readString(backups.single()))
        assertEquals("kept", app.state.value.environment.adbPath)
        assertFalse(app.state.value.uiPreferencesSaved)
        DesktopPreferencesStore(app).update { DesktopPreferences() }
        assertTrue(AppConfigStore(root).state.value.uiPreferencesSaved)
    }

    @Test fun versionTwoLibraryPreservesAllProfilesRerollsAndUndoWithoutReadingFallbacks() {
        val root = directory.root.toPath()
        val settings = Files.createDirectories(root.resolve("settings"))
        val profile = StrategyProfile("kept", "原策略", revision = 6)
        val other = StrategyProfile("other", "备选", "备注", 8, LabyrinthStrategySettings(playerWeight = 11))
        val rerolls = mapOf(18L to LabyrinthRerollSettings(guildId = 8))
        val undo = StrategyImportUndo(profile.id, listOf(profile, other), emptyMap())
        val library = StrategyLibrary(other.id, listOf(profile, other), rerolls, 22, undo)
        val old = buildJsonObject { put("version", 2); put("library", ControlModelCodec.encode(library)) }
        Files.writeString(settings.resolve("strategies.json"), old.toString())
        val store = DesktopStrategyStore(root, { error("unexpected migration") }, {}, legacyRerolls = { error("unexpected migration") })
        val expected = library.copy(globalRules = other.settings.extractGlobalRules())
        assertEquals(expected, store.library.value)
        assertEquals(expected, DesktopStrategyStore(root, { error("already migrated") }, {}).library.value)
    }

    @Test fun legacyEntryArrayMapsSurviveStrategyLibraryMigration() {
        val root = directory.root.toPath()
        val file = Files.createDirectories(root.resolve("settings")).resolve("strategies.json")
        val raw = """{"version":2,"library":{"activeId":"kept","profiles":[{"id":"kept","name":"原策略",
            "settings":{"personalRoleScores":[{"_k":"100101","_v":77}],"openingRosters":[]}}],
            "rerolls":[{"_k":18,"_v":{"guildId":8}}],"revision":22}}"""
        Files.writeString(file, raw)
        val previous = ControlModelCodec.decode<StrategyLibrary>(Json.parseToJsonElement(raw).jsonObject.getValue("library"))
        assertEquals(77, previous.active.settings.personalRoleScores["100101"])
        assertEquals(8, previous.rerolls.getValue(18L).guildId)

        val store = DesktopStrategyStore(root, { LabyrinthStrategySettings() }, {})
        val expected = previous.copy(globalRules = previous.active.settings.extractGlobalRules())
        assertEquals(expected, store.library.value)
        assertEquals(expected, DesktopStrategyStore(root, { error("already migrated") }, {}).library.value)
    }

    @Test fun legacyLabyrinthSnapshotTakesPrecedenceAndRetainsUndo() = runBlocking {
        val root = directory.root.toPath()
        val file = Files.createDirectories(root.resolve("files")).resolve("labyrinth-configuration-v1.json")
        val previous = LabyrinthConfigurationUndo(LabyrinthStrategySettings(playerWeight = 18),
            mapOf(2L to LabyrinthRerollSettings(guildId = 6)), setOf(LabyrinthConfigModule.REROLL), 2L)
        val snapshot = LabyrinthConfigurationValues(LabyrinthStrategySettings(playerWeight = 35),
            mapOf(2L to LabyrinthRerollSettings(guildId = 4)), previous)
        val raw = Json.encodeToString(LabyrinthConfigurationValues.serializer(), snapshot)
        Files.writeString(file, raw)
        val store = DesktopStrategyStore(root, { error("older source") }, {}, legacyRerolls = { error("older source") })
        assertEquals(snapshot.strategy, store.state.value)
        assertEquals(snapshot.rerolls, store.library.value.rerolls)
        store.undoImport(store.library.value.revision)
        assertEquals(previous.strategy, store.state.value)
        assertEquals(previous.rerolls, store.library.value.rerolls)
        assertEquals(raw, Files.readString(file))
    }

    @Test fun oldLibraryAndAccountPreferencesMigrateOnceWithoutLosingIdentityOrCandidates() {
        val root = directory.root.toPath()
        val profile = StrategyProfile("kept-id", "旧策略", revision = 7, settings = LabyrinthStrategySettings(playerWeight = 19))
        val oldLibrary = JsonObject(ControlModelCodec.encode(StrategyLibrary(profile.id, listOf(profile))).jsonObject - setOf("rerolls", "revision", "undoImport"))
        val old = buildJsonObject { put("version", 1); put("library", oldLibrary) }.toString()
        val file = root.resolve("settings/strategies.json")
        Files.createDirectories(file.parent); Files.writeString(file, old)
        val rerolls = mapOf(17L to LabyrinthRerollSettings(guildId = 10, maxAttempts = "621"), 23L to LabyrinthRerollSettings(guildId = 6))
        val store = DesktopStrategyStore(root, { error("existing strategy") }, {}, legacyRerolls = { rerolls })
        assertEquals(profile, store.library.value.active)
        assertEquals(rerolls, store.library.value.rerolls)
        val backup = Files.list(file.parent).use { paths -> paths.filter { it.fileName.toString().startsWith("strategies.before-upgrade-") }.toList().single() }
        assertEquals(old, Files.readString(backup))
        val reopened = DesktopStrategyStore(root, { error("no remigration") }, {}, legacyRerolls = { error("no remigration") })
        assertEquals(store.library.value, reopened.library.value)
    }

    @Test fun legacyRerollPreferencesDefaultOnlyTheCorruptAccount() {
        val root = directory.root.toPath()
        val file = Files.createDirectories(root.resolve("shared_prefs")).resolve("labyrinth-reroll-settings.json")
        val saved = LabyrinthRerollSettings(guildId = 10, maxAttempts = "621", retireExisting = false)
        val encoded = JsonPrimitive(Json.encodeToString(LabyrinthRerollSettings.serializer(), saved))
        val raw = """{"account.23":{"type":"string","value":null},"account.17":{"type":"string","value":$encoded}}"""
        Files.writeString(file, raw)

        val context = AppContext(directory.root) { fail("unexpected recovery of $it") }
        val store = DesktopStrategyStore(context, transient = false) { fail(it) }
        assertEquals(mapOf(17L to saved, 23L to LabyrinthRerollSettings()), store.library.value.rerolls)
        assertEquals(raw, Files.readString(file))

        val reopened = DesktopStrategyStore(AppContext(directory.root), transient = false) { fail(it) }
        assertEquals(store.library.value, reopened.library.value)
    }

    @Test fun moduleImportAndUndoAreAtomicAccountScopedAndRejectStalePreviews() = runBlocking {
        val root = directory.root.toPath()
        val originalSettings = LabyrinthStrategySettings(playerWeight = 29, personalRoleScores = mapOf("100101" to 77))
        var store = DesktopStrategyStore(root, { originalSettings }, {})
        store.save(7, LabyrinthRerollSettings(guildId = 7))
        store.save(9, LabyrinthRerollSettings(guildId = 9))
        val baseline = store.library.value
        val card = LabyrinthCustomEventCatalog.cards.first()
        val shared = LabyrinthSharedConfiguration("test", 1,
            strategy = originalSettings.copy(playerWeight = 41, eventCustomizationEnabled = true,
                eventChoiceOverrides = mapOf(card.runtimeName to card.choices.last().runtimeName), personalRoleScores = emptyMap()),
            personalScores = emptyMap(), reroll = LabyrinthRerollSettings(guildId = 10))
        val modules = setOf(LabyrinthConfigModule.STRATEGY, LabyrinthConfigModule.REROLL)
        store.importConfiguration(shared, modules, baseline.activeId, 7, false, baseline.revision)
        assertEquals(originalSettings.personalRoleScores, store.state.value.personalRoleScores)
        assertEquals(41, store.state.value.playerWeight)
        assertFalse(store.state.value.eventCustomizationEnabled)
        assertEquals(baseline.effectiveGlobalRules, store.globalRules.value)
        assertEquals(10, store.load(7).guildId)
        assertEquals(9, store.load(9).guildId)
        assertEquals(originalSettings, baseline.active.settings)
        val imported = store.library.value
        assertThrows(IllegalStateException::class.java) { runBlocking {
            store.importConfiguration(shared, modules, baseline.activeId, 7, false, baseline.revision)
        } }
        assertEquals(imported, store.library.value)
        store = DesktopStrategyStore(root, { error("must load") }, {})
        store.undoImport(store.library.value.revision)
        assertEquals(originalSettings, store.state.value)
        assertEquals(baseline.effectiveGlobalRules, store.globalRules.value)
        assertEquals(baseline.rerolls, store.library.value.rerolls)
        assertTrue(store.library.value.active.revision > imported.active.revision)
        assertNull(store.library.value.undoImport)

        val beforeFailure = store.library.value
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            store.importConfiguration(shared, setOf(LabyrinthConfigModule.PERSONAL_SCORES), baseline.activeId,
                null, false, beforeFailure.revision)
        } }
        assertEquals(beforeFailure, store.library.value)
        val file = root.resolve("settings/strategies.json")
        val saved = Files.readString(file)
        Files.move(file, file.resolveSibling("retained.json")); Files.createDirectory(file)
        assertThrows(Exception::class.java) { runBlocking {
            store.importConfiguration(shared, modules, baseline.activeId, 7, false, beforeFailure.revision)
        } }
        assertEquals(beforeFailure, store.library.value)
        assertEquals(saved, Files.readString(file.resolveSibling("retained.json")))
    }

    @Test fun preSplitV3LibraryMigratesGlobalRulesOnceFromActiveProfileAndSurvivesProfileSwitch() = runBlocking {
        val root = directory.root.toPath()
        val file = Files.createDirectories(root.resolve("settings")).resolve("strategies.json")
        val card = LabyrinthCustomEventCatalog.cards.first()
        val activeSettings = LabyrinthStrategySettings(
            playerWeight = 82,
            bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
            singleBossRetryCountBeforeMulti = 4,
            normalBattleSkipTeamSelectionEnabled = true,
            buyRelics = true,
            refreshShop = false,
            refreshFromArea = 2,
            eventCustomizationEnabled = true,
            eventChoiceOverrides = LabyrinthStrategySettings.DEFAULT_EVENT_CHOICE_OVERRIDES +
                (card.runtimeName to card.choices.last().runtimeName),
            openingRosters = mapOf(1 to listOf(listOf("100101"), listOf("100201"), listOf("100301"))),
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
            specialEquipmentKinds = setOf(LabyrinthCombatKind.BOSS),
            responseIntervalMillis = RESPONSE_INTERVAL_STANDARD,
        )
        val inactiveSettings = LabyrinthStrategySettings(playerWeight = 35, bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM)
        val legacyV3 = StrategyLibrary(
            activeId = "active-p",
            profiles = listOf(
                StrategyProfile("active-p", "旧启用策略", revision = 3, settings = activeSettings),
                StrategyProfile("other-p", "备选策略", revision = 2, settings = inactiveSettings),
            ),
            revision = 9,
            globalRules = null,
        )
        val rawData = JsonObject(jsonWithDefaults.encodeToJsonElement(
            com.landosol.toolbox.labyrinth.config.StrategyLibrary.serializer(), legacyV3,
        ).jsonObject - "globalRules")
        val envelope = buildJsonObject {
            put("schemaVersion", 3)
            put("version", 3)
            put("data", rawData)
        }
        Files.writeString(file, envelope.toString())

        val store = DesktopStrategyStore(root, { error("must load existing v3") }, {})
        val migratedGlobal = activeSettings.extractGlobalRules()
        assertEquals(migratedGlobal, store.library.value.globalRules)
        assertEquals(migratedGlobal, store.globalRules.value)
        assertEquals(activeSettings, store.state.value)

        // Switching normal-rule profile must NEVER overwrite migrated global rules.
        store.activate("other-p")
        assertEquals(migratedGlobal, store.globalRules.value)
        assertEquals(inactiveSettings.withGlobalRules(migratedGlobal), store.state.value)

        // Editing global rules independently persists atomically across reloads.
        val updatedGlobal = migratedGlobal.copy(refreshShop = true, refreshFromArea = 4)
        store.saveGlobalRules(updatedGlobal)
        val reloaded = DesktopStrategyStore(root, { error("must not re-migrate") }, {})
        assertEquals(updatedGlobal, reloaded.globalRules.value)
        assertEquals("other-p", reloaded.library.value.activeId)
        assertEquals(inactiveSettings.withGlobalRules(updatedGlobal), reloaded.state.value)
    }

    @Test fun appConfigV1UpgradesBeta7DisabledSwitchesOnceAndPersistsV2OptOuts() {
        val root = directory.root.toPath()
        val settingsDir = Files.createDirectories(root.resolve("settings"))
        val file = settingsDir.resolve("app.json")
        val v1Config = AppConfig(
            environment = DesktopSettings(
                adbPath = "D:/tools/adb.exe",
                battleOnnxEnabled = false,
                pathBPlanningEnabled = false,
                battleModelStyle = "CONSERVATIVE",
            ),
            ui = DesktopPreferences(theme = DesktopThemeMode.DARK),
            uiPreferencesSaved = true,
        )
        val v1Envelope = buildJsonObject {
            put("schemaVersion", 1)
            put("data", jsonWithDefaults.encodeToJsonElement(AppConfig.serializer(), v1Config))
        }.toString()
        Files.writeString(file, v1Envelope)

        val store = AppConfigStore(root) { fail("unexpected recovery of $it") }
        assertTrue(store.state.value.environment.battleOnnxEnabled)
        assertTrue(store.state.value.environment.pathBPlanningEnabled)
        assertEquals("D:/tools/adb.exe", store.state.value.environment.adbPath)
        assertEquals("CONSERVATIVE", store.state.value.environment.battleModelStyle)
        assertEquals(DesktopThemeMode.DARK, store.state.value.ui.theme)
        val backup = Files.list(settingsDir).use { paths ->
            paths.filter { it.fileName.toString().startsWith("app.before-upgrade-") }.toList().single()
        }
        assertEquals(v1Envelope, Files.readString(backup))
        assertEquals(2, Json.parseToJsonElement(Files.readString(file)).jsonObject["schemaVersion"]?.jsonPrimitive?.int)

        // User opt-outs saved at v2 MUST persist across restarts.
        DesktopSettingsStore(store).update { it.copy(battleOnnxEnabled = false, pathBPlanningEnabled = false) }
        val reopened = AppConfigStore(root) { fail("unexpected recovery of $it") }
        assertFalse(reopened.state.value.environment.battleOnnxEnabled)
        assertFalse(reopened.state.value.environment.pathBPlanningEnabled)

        // Higher future schema version refuses to load without overwriting.
        val future = """{"schemaVersion":3,"data":{}}"""
        Files.writeString(file, future)
        assertThrows(IllegalStateException::class.java) { AppConfigStore(root) { fail("not corrupt") } }
        assertEquals(future, Files.readString(file))
    }

    @Test fun strategiesV3ConservativeUpgradeMovesUntouchedBeta7DefaultsAndPreservesCustomizations() = runBlocking {
        val root = directory.root.toPath()
        val settingsDir = Files.createDirectories(root.resolve("settings"))
        val file = settingsDir.resolve("strategies.json")

        val beta7DefaultGlobal = LabyrinthGlobalRules(
            bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM,
            singleBossRetryCountBeforeMulti = 2,
            refreshFromArea = 5,
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.OFF,
            specialEquipmentKinds = setOf(LabyrinthCombatKind.NORMAL, LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS),
        )
        val beta7DefaultReroll = LabyrinthRerollSettings(
            guildId = 3,
            routeEvaluationMode = LabyrinthRouteEvaluationMode.VALUE_ROUTE,
            valueAllowance = 1,
            thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC,
            area3BossIds = setOf(312505, 319604),
            area5BossIds = setOf(310103),
            customNodePlan = LabyrinthCustomNodePlan(thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC),
        )
        val customizedReroll = LabyrinthRerollSettings(
            guildId = 5,
            routeEvaluationMode = LabyrinthRouteEvaluationMode.LEGACY_TEMPLATE,
            valueAllowance = 2,
            thirdBlockChoice = LabyrinthThirdBlockChoice.EVENT,
            area3BossIds = setOf(303306),
            area5BossIds = setOf(301701),
            customNodePlan = LabyrinthCustomNodePlan(
                area1Column3 = com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.EVENT,
                thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC,
            ),
        )
        val customNodesReroll = LabyrinthRerollSettings(
            guildId = 6,
            routeEvaluationMode = LabyrinthRouteEvaluationMode.CUSTOM_NODES,
            valueAllowance = 3,
            thirdBlockChoice = LabyrinthThirdBlockChoice.EVENT,
            area3BossIds = emptySet(),
            area5BossIds = setOf(310103, 301701),
            customNodePlan = LabyrinthCustomNodePlan(thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC),
        )
        val profile = StrategyProfile(
            "p1", "我的策略", revision = 4,
            settings = LabyrinthStrategySettings(
                playerWeight = 55,
                bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM,
                singleBossRetryCountBeforeMulti = 2,
                refreshFromArea = 5,
                specialEquipmentKinds = setOf(LabyrinthCombatKind.NORMAL, LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS),
            ),
        )
        val undo = StrategyImportUndo(profile.id, listOf(profile), mapOf(1L to beta7DefaultReroll))
        val v3Library = StrategyLibrary(
            activeId = profile.id,
            profiles = listOf(profile),
            rerolls = mapOf(1L to beta7DefaultReroll, 2L to customizedReroll, 3L to customNodesReroll),
            revision = 11,
            undoImport = undo,
            globalRules = beta7DefaultGlobal,
        )
        val v3Envelope = buildJsonObject {
            put("schemaVersion", 3)
            put("version", 3)
            put("data", jsonWithDefaults.encodeToJsonElement(
                com.landosol.toolbox.labyrinth.config.StrategyLibrary.serializer(), v3Library,
            ))
        }.toString()
        Files.writeString(file, v3Envelope)

        val store = DesktopStrategyStore(root, { error("must load v3") }, { fail(it) })
        val upgraded = store.library.value
        val backup = Files.list(settingsDir).use { paths ->
            paths.filter { it.fileName.toString().startsWith("strategies.before-upgrade-") }.toList().single()
        }
        assertEquals(v3Envelope, Files.readString(backup))
        assertEquals(4, Json.parseToJsonElement(Files.readString(file)).jsonObject["schemaVersion"]?.jsonPrimitive?.int)

        // Untouched beta7 global defaults upgrade cleanly.
        assertEquals(LabyrinthBossTeamMode.SINGLE_TEAM, upgraded.globalRules!!.bossTeamMode)
        assertEquals(0, upgraded.globalRules!!.singleBossRetryCountBeforeMulti)
        assertEquals(3, upgraded.globalRules!!.refreshFromArea)
        assertEquals(LabyrinthSpecialEquipmentMode.OFF, upgraded.globalRules!!.specialEquipmentMode)
        assertEquals(setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS), upgraded.globalRules!!.specialEquipmentKinds)

        // Untouched beta7 per-account reroll defaults upgrade cleanly while keeping guildId & area3BossIds.
        val upgradedDefaultReroll = upgraded.rerolls.getValue(1L)
        assertEquals(3, upgradedDefaultReroll.guildId)
        assertEquals(LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP, upgradedDefaultReroll.routeEvaluationMode)
        assertEquals(0, upgradedDefaultReroll.valueAllowance)
        assertEquals(LabyrinthThirdBlockChoice.EITHER, upgradedDefaultReroll.thirdBlockChoice)
        assertEquals(setOf(312505, 319604), upgradedDefaultReroll.area3BossIds)
        assertTrue(upgradedDefaultReroll.area5BossIds.isEmpty())
        assertEquals(LabyrinthThirdBlockChoice.EITHER, upgradedDefaultReroll.customNodePlan.thirdBlockChoice)

        // Customized reroll accounts, customNodePlan, normal profiles, and undoImport remain 100% intact.
        assertEquals(customizedReroll, upgraded.rerolls.getValue(2L))
        assertEquals(customNodesReroll, upgraded.rerolls.getValue(3L))
        assertEquals(listOf(profile), upgraded.profiles)
        assertEquals(undo, upgraded.undoImport)

        // Explicit opt-backs saved at v4 MUST persist on reopen!
        store.saveGlobalRules(beta7DefaultGlobal)
        store.save(1L, beta7DefaultReroll)
        val reopened = DesktopStrategyStore(root, { error("must not re-migrate") }, { fail(it) })
        assertEquals(beta7DefaultGlobal, reopened.globalRules.value)
        assertEquals(beta7DefaultReroll, reopened.load(1L))
    }

    @Test fun strategiesV3PreservesCustomizedGlobalRulesWithoutOverwriting() {
        val root = directory.root.toPath()
        val settingsDir = Files.createDirectories(root.resolve("settings"))
        val file = settingsDir.resolve("strategies.json")
        val customGlobal = LabyrinthGlobalRules(
            bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
            singleBossRetryCountBeforeMulti = 4,
            refreshFromArea = 4,
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
            specialEquipmentKinds = setOf(LabyrinthCombatKind.NORMAL, LabyrinthCombatKind.BOSS),
        )
        val profile = StrategyProfile("p1", "我的策略", revision = 2)
        val v3Library = StrategyLibrary(activeId = profile.id, profiles = listOf(profile), globalRules = customGlobal)
        val envelope = buildJsonObject {
            put("schemaVersion", 3)
            put("version", 3)
            put("data", jsonWithDefaults.encodeToJsonElement(
                com.landosol.toolbox.labyrinth.config.StrategyLibrary.serializer(), v3Library,
            ))
        }.toString()
        Files.writeString(file, envelope)

        val store = DesktopStrategyStore(root, { error("must load v3") }, { fail(it) })
        assertEquals(customGlobal, store.globalRules.value)

        // Future v5 refuses downgrade without touching file.
        val future = """{"schemaVersion":5,"version":5,"data":{}}"""
        Files.writeString(file, future)
        assertThrows(IllegalStateException::class.java) { DesktopStrategyStore(root, { error("future") }, { fail(it) }) }
        assertEquals(future, Files.readString(file))
    }
}
