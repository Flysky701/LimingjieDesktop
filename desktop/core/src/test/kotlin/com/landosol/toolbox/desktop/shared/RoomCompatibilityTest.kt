package com.landosol.toolbox.desktop.shared

import com.landosol.toolbox.core.AppContext
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.landosol.toolbox.data.local.AccountEntity
import com.landosol.toolbox.data.local.AppDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RoomCompatibilityTest {
    private fun account(alias: String) = AccountEntity(alias = alias, serverId = "bilibili", gameUid = null, credentialKey = "test-$alias", isSelected = false, createdAt = 1, updatedAt = 1)
    @Test fun transactionsRollbackFlowAndForeignKeys() = runBlocking {
        val context = AppContext(Files.createTempDirectory("desktop room 中文").toFile())
        val db = AppDatabase.create(context)
        try {
            val id = db.writeTransaction {
                val id = db.accountDao().insert(account("保留"))
                assertNotNull(db.accountDao().getById(id))
                id
            }
            try {
                db.writeTransaction { db.accountDao().insert(account("回滚")); throw IllegalStateException("rollback fixture") }
                fail("Expected transaction failure")
            } catch (expected: IllegalStateException) { assertEquals("rollback fixture", expected.message) }
            assertEquals(1, db.accountDao().count())
            assertEquals("保留", withTimeout(5000) { db.accountDao().observeAll().first() }.single().alias)
            db.seedRelatedRecordsForTest(id)
            assertEquals(1, db.featureProfileDao().countForAccount(id))
            db.accountDao().deleteById(id)
            assertEquals(0, db.featureProfileDao().countForAccount(id))
            assertEquals(0, db.labyrinthRouteDao().countForAccount(id))
        } finally { db.close() }
    }
    @Test fun failedSharedProjectionLeavesAliasesSelectionAndRecordsIntact() = runBlocking {
        val context = AppContext(Files.createTempDirectory("shared-projection-rollback").toFile())
        val db = AppDatabase.create(context)
        try {
            val dao = db.accountDao()
            val original = account("复用别名").copy(id = 5, isSelected = true)
            dao.insert(original)
            dao.insert(account("其他账号").copy(id = 9))
            db.seedRelatedRecordsForTest(5)
            val rejected = original.copy(id = 6, credentialKey = "test-其他账号")
            assertTrue(runCatching { dao.bindSharedProjection(rejected) }.isFailure)
            assertEquals(original, dao.getById(5))
            assertEquals(5L, dao.getSelected()!!.id)
            assertNull(dao.getById(6))
            assertEquals(2, dao.count())
            assertEquals(1, db.labyrinthRouteDao().countForAccount(5))
            assertEquals(1, db.featureProfileDao().countForAccount(5))
        } finally { db.close() }
    }

    @Test fun oldSchemasMigrateWithIdentityAndPreserveAccounts() = runBlocking {
        val schemas = File("schemas/com.landosol.toolbox.data.local.AppDatabase")
        val expectedIdentity = Json.parseToJsonElement(File(schemas, "5.json").readText())
            .jsonObject.getValue("database").jsonObject.getValue("identityHash").jsonPrimitive.content
        assertEquals("043adf7c9b50c40e8e038c2650f440dd", expectedIdentity)
        for (version in 1..5) {
            val context = AppContext(Files.createTempDirectory("migration-$version").toFile())
            val path = File(context.dataDir, "databases/${AppDatabase.FILE_NAME}").apply { parentFile.mkdirs() }
            val schema = Json.parseToJsonElement(File(schemas, "$version.json").readText())
                .jsonObject.getValue("database").jsonObject
            if (version == 4) assertEquals("bfde7e38b202249fe444412498f13b28", schema.getValue("identityHash").jsonPrimitive.content)
            BundledSQLiteDriver().open(path.path).use { connection ->
                for (element in schema.getValue("entities").jsonArray) {
                    val entity = element.jsonObject
                    val table = entity.getValue("tableName").jsonPrimitive.content
                    connection.execSQL(entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                    for (index in entity.getValue("indices").jsonArray) {
                        connection.execSQL(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                    }
                }
                for (query in schema.getValue("setupQueries").jsonArray) connection.execSQL(query.jsonPrimitive.content)
                connection.execSQL("PRAGMA user_version = $version")
                connection.execSQL("INSERT INTO accounts(alias,server_id,game_uid,credential_key,is_selected,created_at,updated_at) VALUES('migration','bilibili',NULL,'fixture',0,1,1)")
                if (version == 4) {
                    connection.execSQL("INSERT INTO labyrinth_run_states VALUES ('account:unbound', NULL, 'ACTIVE', 'NODE_SELECTION', 0, 100, 200)")
                    connection.execSQL("INSERT INTO labyrinth_run_relics VALUES ('account:unbound', 'a', 'a', '守备', '2', '', 0.9, 100, 200, 7)")
                    connection.execSQL("INSERT INTO labyrinth_run_characters VALUES ('account:unbound', '1001', 'role', 0, 0.9, 100, 200)")
                }
            }
            val db = AppDatabase.create(context)
            try { assertEquals("migration", db.accountDao().getFirst()!!.alias); assertEquals(1, db.accountDao().count()) }
            finally { db.close() }
            BundledSQLiteDriver().open(path.path).use { connection ->
                connection.prepare("SELECT identity_hash FROM room_master_table WHERE id=42").use { statement ->
                    assertTrue(statement.step()); assertEquals(expectedIdentity, statement.getText(0))
                }
                if (version == 4) {
                    connection.prepare("SELECT attribute_bonus, first_seen_at, last_seen_at FROM labyrinth_run_relics").use {
                        assertTrue(it.step()); assertEquals("2", it.getText(0)); assertEquals(100L, it.getLong(1)); assertEquals(200L, it.getLong(2)); assertFalse(it.step())
                    }
                    connection.prepare("SELECT * FROM labyrinth_run_relic_stacks").use { assertFalse(it.step()) }
                    connection.prepare("SELECT character_id FROM labyrinth_run_characters").use { assertTrue(it.step()); assertEquals("1001", it.getText(0)) }
                    connection.prepare("SELECT opening_enter_id, opening_relics_complete FROM labyrinth_run_states").use {
                        assertTrue(it.step()); assertTrue(it.isNull(0)); assertEquals(0L, it.getLong(1))
                    }
                    connection.prepare("PRAGMA foreign_key_check").use { assertFalse(it.step()) }
                }
            }
        }
    }
}
