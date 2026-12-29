package com.landosol.toolbox.desktop.app.adapters.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.landosol.toolbox.labyrinth.*
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountRoleBlockStoreTest {
    @get:Rule val directory = TemporaryFolder()
    private val root get() = directory.root.toPath()
    private val overrides = mapOf("1002" to AccountRoleManualOverride.FORCE_BLOCK)
    private val thresholds = AccountRoleAutoBlockThresholds(minLevel = 80)

    @Test fun distinctAccountsPersistAndEvaluateIndependently() {
        val store = AccountRoleBlockStore(root)
        store.reportSync(1, 0, "cn-bilibili", "21", roster(21))
        store.updateConfig(1, thresholds, overrides)
        store.reportSync(2, 0, "cn-bilibili", "21", roster(21, "1003"))

        val reopened = AccountRoleBlockStore(root)
        assertEquals(setOf("1002"), reopened.loadDetail(1).policy.blockedCharacterIds)
        assertEquals(setOf("1002"), reopened.loadDetail(1).rosterSummary?.ownedUnits?.keys)
        assertEquals(setOf("1003"), reopened.loadDetail(2).rosterSummary?.ownedUnits?.keys)
        assertTrue(reopened.loadDetail(2).policy.blockedCharacterIds.isEmpty())
        assertTrue(Files.exists(root.resolve("account-role-blocking/account-1.json")))
        assertTrue(Files.exists(root.resolve("account-role-blocking/account-2.json")))
    }

    @Test fun suspendedProfilesRejectStaleWritesAndRestoreOnlyForMatchingIdentity() {
        val store = AccountRoleBlockStore(root)
        store.reportSync(1, 0, "cn-bilibili", "21", roster(21))
        val original = store.updateConfig(1, thresholds, overrides)
        assertEquals(original, store.loadDetail(1))
        store.requireReverification(1)
        val paused = store.loadDetail(1)
        assertEquals(1L, paused.summary.identityGeneration)
        assertTrue(paused.summary.reverificationRequired)
        assertTrue(paused.policy.blockedCharacterIds.isEmpty())
        assertFalse(paused.evaluation.detailsByCharacterId.getValue("1002").effectiveBlocked)
        val whilePaused = assertThrows(IllegalStateException::class.java) {
            store.updateConfig(1, AccountRoleAutoBlockThresholds(), emptyMap())
        }
        assertEquals("账号凭证已变更，请先重新同步练度再保存", whilePaused.message)
        assertFalse(store.reportSync(1, 0, "cn-bilibili", "21", roster(21, "1003")).accepted)
        assertEquals(paused, store.loadDetail(1))

        val absent = AccountRosterSyncResult(AccountRosterSyncStatus.ABSENT)
        assertTrue(store.reportSync(1, 1, "cn-bilibili", "21", absent).accepted)
        assertEquals(original.policy.blockedCharacterIds, store.loadDetail(1).policy.blockedCharacterIds)
        assertEquals(original.rosterSummary, store.loadDetail(1).rosterSummary)

        store.reportSync(1, 1, "cn-bilibili", "22", absent)
        assertTrue(store.loadDetail(1).manualOverrides.isEmpty())
        assertNull(store.loadDetail(1).rosterSummary)
        store.updateConfig(1, AccountRoleAutoBlockThresholds(), mapOf("1003" to AccountRoleManualOverride.FORCE_BLOCK))
        store.reportSync(1, 1, "cn-xiaomi", "21", absent)
        assertEquals(AccountRoleAutoBlockThresholds(), store.loadDetail(1).thresholds)
        assertTrue(store.loadDetail(1).manualOverrides.isEmpty())
        store.reportSync(1, 1, "cn-bilibili", "21", absent)
        assertEquals(overrides, store.loadDetail(1).manualOverrides)
        assertEquals(thresholds, store.loadDetail(1).thresholds)
        store.reportSync(1, 1, "cn-bilibili", "22", absent)
        assertEquals(setOf("1003"), store.loadDetail(1).policy.blockedCharacterIds)

        val current = store.loadDetail(1)
        val staleDrafts = listOf(
            original.summary,
            current.summary.copy(activeViewerId = "21"),
            current.summary.copy(activeNamespace = "cn-channel"),
            current.summary.copy(identityGeneration = 0),
        )
        for (stale in staleDrafts) {
            val failure = assertThrows(IllegalStateException::class.java) {
                store.updateConfig(1, thresholds, overrides, stale.identityGeneration, stale.activeNamespace, stale.activeViewerId)
            }
            assertEquals("账号身份已变更，请重新核对角色屏蔽设置后再保存", failure.message)
        }
        assertEquals(current, store.loadDetail(1))
    }

    @Test fun draftFromBeforeFirstSyncCannotOverwriteTheVerifiedProfile() {
        val store = AccountRoleBlockStore(root)
        val unsynced = store.loadDetail(1).summary
        val beforeSync = store.updateConfig(1, thresholds, overrides, unsynced.identityGeneration)
        assertEquals(thresholds, beforeSync.thresholds)
        store.reportSync(1, unsynced.identityGeneration, "cn-bilibili", "21", roster(21))
        val verified = store.loadDetail(1)
        assertEquals(unsynced.identityGeneration, verified.summary.identityGeneration)
        assertThrows(IllegalStateException::class.java) {
            store.updateConfig(1, AccountRoleAutoBlockThresholds(), emptyMap(), unsynced.identityGeneration)
        }
        assertEquals(verified, store.loadDetail(1))
    }

    @Test fun concurrentConfigAndRosterUpdatesMerge() = runBlocking {
        val store = AccountRoleBlockStore(root)
        val start = CountDownLatch(1)
        val config = async(Dispatchers.IO) {
            start.await()
            store.updateConfig(1, thresholds, overrides + ("1003" to AccountRoleManualOverride.FOLLOW_AUTO))
        }
        val sync = async(Dispatchers.IO) {
            start.await()
            store.reportSync(1, 0, "cn-bilibili", "21", roster(21))
        }
        start.countDown()
        config.await()
        assertTrue(sync.await().accepted)
        val detail = store.loadDetail(1)
        assertEquals(2L, detail.summary.revision)
        assertEquals(thresholds, detail.thresholds)
        assertEquals(overrides, detail.manualOverrides)
        assertEquals(roster(21).summary, detail.rosterSummary)
    }

    @Test fun incompleteResultsPreserveLastValidRosterAndRecordOnlySafeStatus() {
        var now = 100L
        val store = AccountRoleBlockStore(root, clock = { now })
        val valid = roster(21)
        store.reportSync(1, 0, "cn-bilibili", "21", valid)
        for (status in listOf(AccountRosterSyncStatus.ABSENT, AccountRosterSyncStatus.EMPTY_OR_MALFORMED, AccountRosterSyncStatus.REQUEST_FAILED)) {
            now += 10
            val result = store.reportSync(1, 0, "cn-bilibili", "21",
                AccountRosterSyncResult(status, roster(99).summary, "raw-payload SID=synthetic-token"))
            assertEquals(status, result.summary.syncStatus)
            assertEquals(now, result.summary.lastSyncAttemptAtEpochMs)
            assertEquals(100L, result.summary.lastSuccessfulSyncAtEpochMs)
            assertNotNull(result.summary.lastSyncErrorSummary)
            assertEquals(valid.summary, store.loadDetail(1).rosterSummary)
        }
        val json = Files.readString(root.resolve("account-role-blocking/account-1.json"))
        assertFalse(json.contains("raw-payload"))
        assertFalse(json.contains("synthetic-token"))
    }

    @Test fun corruptConfigurationIsBackedUpAndDeletingEvictsItsHandle() {
        val path = root.resolve("account-role-blocking/account-1.json")
        Files.createDirectories(path.parent)
        Files.writeString(path, "{broken")
        val backups = mutableListOf<java.nio.file.Path>()
        val store = AccountRoleBlockStore(root, onRecovered = { backups.add(it) })
        assertTrue(store.loadDetail(1).policy.blockedCharacterIds.isEmpty())
        assertEquals("{broken", Files.readString(backups.single()))
        assertTrue(backups.single().fileName.toString().startsWith("account-1.corrupt-"))
        store.updateConfig(1, thresholds, overrides)
        store.delete(1)
        assertFalse(Files.exists(path))
        assertTrue(Files.exists(backups.single()))
        assertTrue(store.loadDetail(1).manualOverrides.isEmpty())
    }

    @Test fun cnCatalogOverlayReloadsAfterReplacementAndFallsBackWhenRemoved() {
        val path = root.resolve("master_cn.db")
        val store = AccountRoleBlockStore(root, databaseFile = { path.toFile().takeIf { it.isFile } },
            databaseVersion = { "999999999999" })
        val bundled = store.loadDetail(1).catalogSourceDbVersion
        BundledSQLiteDriver().open(path.toString()).use { db ->
            db.execSQL("CREATE TABLE labyrinth_npc_unit_enhance_data (enhance_id, unit_level, promotion_level, rarity, unique_equipment_level_1, unique_equipment_level_2)")
            db.execSQL("INSERT INTO labyrinth_npc_unit_enhance_data VALUES (1, 100, 10, 3, 1, 0)")
            db.execSQL("CREATE TABLE labyrinth_npc_unit_data (unit_id, enhance_id, start_time)")
            db.execSQL("INSERT INTO labyrinth_npc_unit_data VALUES (100201, 1, '2026-01-01')")
            db.execSQL("CREATE TABLE unit_unique_equipment (unit_id, equip_slot)")
            db.execSQL("INSERT INTO unit_unique_equipment VALUES (100201, 1)")
        }
        val overlay = store.loadDetail(1)
        assertEquals("999999999999", overlay.catalogSourceDbVersion)
        assertEquals("1002", overlay.catalogUnits.single().characterId)
        assertTrue(overlay.catalogUnits.single().hasUniqueEquip1)
        val modified = Files.getLastModifiedTime(path)
        BundledSQLiteDriver().open(path.toString()).use { db ->
            db.execSQL("UPDATE unit_unique_equipment SET equip_slot = 2")
        }
        Files.setLastModifiedTime(path, FileTime.fromMillis(modified.toMillis() + 2000))
        assertTrue(store.loadDetail(1).catalogUnits.single().hasUniqueEquip2)
        Files.delete(path)
        assertEquals(bundled, store.loadDetail(1).catalogSourceDbVersion)
    }

    private fun roster(viewerId: Long, id: String = "1002") = AccountRosterSyncResult(
        AccountRosterSyncStatus.SYNCED,
        AccountRosterSummary(syncedAtEpochMs = 80L, viewerId = viewerId, complete = true,
            ownedUnits = mapOf(id to AccountOwnedUnitSummary(id, level = 50))),
    )
}
