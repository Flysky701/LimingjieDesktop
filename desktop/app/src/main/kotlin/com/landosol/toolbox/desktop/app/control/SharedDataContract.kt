package com.landosol.toolbox.desktop.app.control

import com.landosol.toolbox.desktop.app.adapters.storage.DesktopRunRecord
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopPreferences
import com.landosol.toolbox.desktop.platform.DesktopSettings
import com.landosol.toolbox.labyrinth.AccountRoleAutoBlockThresholds
import com.landosol.toolbox.labyrinth.AccountRoleBlockingEvaluation
import com.landosol.toolbox.labyrinth.AccountRoleManualOverride
import com.landosol.toolbox.labyrinth.AccountRosterSummary
import com.landosol.toolbox.labyrinth.AccountRosterSyncResult
import com.landosol.toolbox.labyrinth.AccountRosterSyncStatus
import com.landosol.toolbox.labyrinth.LabyrinthAccountBlockPolicy
import com.landosol.toolbox.labyrinth.LabyrinthGlobalRules
import com.landosol.toolbox.labyrinth.LabyrinthNpcCatalogUnit
import com.landosol.toolbox.labyrinth.LabyrinthRerollSettings
import com.landosol.toolbox.labyrinth.LabyrinthStrategySettings
import com.landosol.toolbox.protocol.bilibili.GameServer
import kotlinx.serialization.Serializable

/** Passed through worker environment, never command lines, snapshots, logs, or device files. */
data class SharedDataEndpoint(val port: Int, val token: String, val authorityId: String) {
    override fun toString() = "SharedDataEndpoint(port=$port, authorityId=$authorityId, token=REDACTED)"
    companion object {
        const val PORT_ENV = "LIMINGJIE_SHARED_DATA_PORT"
        const val TOKEN_ENV = "LIMINGJIE_SHARED_DATA_TOKEN"
        const val AUTHORITY_ENV = "LIMINGJIE_SHARED_DATA_AUTHORITY"
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): SharedDataEndpoint {
            val port = requireNotNull(environment[PORT_ENV]?.toIntOrNull()) { "共享数据服务地址缺失" }
            val token = requireNotNull(environment[TOKEN_ENV]) { "共享数据服务认证信息缺失" }
            val authority = requireNotNull(environment[AUTHORITY_ENV]) { "共享数据身份缺失" }
            require(port in 1..65535 && token.length >= 32 && authority.matches(Regex("[a-f0-9]{64}"))) { "共享数据服务参数无效" }
            return SharedDataEndpoint(port, token, authority)
        }
    }
}

@Serializable
data class SharedAccountMetadata(val id: Long, val alias: String, val serverId: String, val gameUid: String?, val updatedAt: Long)

/** Worker snapshots carry counts and status only. The viewer ID is the last verified identity while paused. */
@Serializable
data class AccountRoleBlockSnapshotSummary(
    val accountId: Long,
    val revision: Long = 0L,
    val identityGeneration: Long = 0L,
    val syncStatus: AccountRosterSyncStatus? = null,
    val lastSyncAttemptAtEpochMs: Long? = null,
    val lastSuccessfulSyncAtEpochMs: Long? = null,
    val lastSyncErrorSummary: String? = null,
    val ownedCount: Int = 0,
    val effectiveBlockedCount: Int = 0,
    val autoBlockedCount: Int = 0,
    val manualBlockedCount: Int = 0,
    val manualAllowedCount: Int = 0,
    val reverificationRequired: Boolean = false,
    val activeViewerId: String? = null,
    val activeNamespace: String? = null,
)

@Serializable
data class AccountRoleBlockSyncAck(
    val accepted: Boolean,
    val policy: LabyrinthAccountBlockPolicy,
    val summary: AccountRoleBlockSnapshotSummary,
)

@Serializable
data class AccountRoleBlockDetail(
    val accountId: Long,
    val summary: AccountRoleBlockSnapshotSummary,
    val thresholds: AccountRoleAutoBlockThresholds,
    val manualOverrides: Map<String, AccountRoleManualOverride>,
    val rosterSummary: AccountRosterSummary?,
    val evaluation: AccountRoleBlockingEvaluation,
    val policy: LabyrinthAccountBlockPolicy,
    val catalogSourceDbVersion: String,
    val catalogUnitCount: Int,
    val catalogUnits: List<LabyrinthNpcCatalogUnit>,
    val characterNames: Map<String, String> = emptyMap(),
)

internal fun accountServerKey(server: GameServer): String = if (server.isChannelServer) "cn-channel" else server.storageId

/** Ephemeral task data; credentials remain in worker memory and never enter its durable cache. */
@Serializable
data class SharedTaskData(
    val account: SharedAccountMetadata,
    val loginId: String,
    val password: String,
    val reroll: LabyrinthRerollSettings,
    val strategy: LabyrinthStrategySettings,
    val strategyRevision: Long,
    val settings: DesktopSettings,
    val authenticatedUid: Long? = null,
    val taskDefaults: DesktopPreferences = DesktopPreferences(),
    val strategyIdentity: com.landosol.toolbox.desktop.app.adapters.storage.StrategyIdentity? = null,
    val globalRules: LabyrinthGlobalRules? = null,
    val accountRoleBlockPolicy: LabyrinthAccountBlockPolicy = LabyrinthAccountBlockPolicy.EMPTY,
    val accountRoleBlockSummary: AccountRoleBlockSnapshotSummary? = null,
    val accountRoleCatalogDatabasePath: String? = null,
) {
    override fun toString() = "SharedTaskData(accountId=${account.id}, strategyRevision=$strategyRevision, credentials=REDACTED)"
}

/** One authority; runtime clients do not open or edit its database. */
interface SharedDataAccess {
    val authorityId: String
    suspend fun taskData(accountId: Long): SharedTaskData
    suspend fun settings(): DesktopSettings
    suspend fun updateGameUid(accountId: Long, uid: String)
    suspend fun updateGameUid(accountId: Long, uid: String, identityGeneration: Long) = updateGameUid(accountId, uid)
    suspend fun saveReroll(accountId: Long, value: LabyrinthRerollSettings)
    suspend fun putRecord(sessionId: String, deviceName: String, accountId: Long?, record: DesktopRunRecord)
    suspend fun reportAccountRosterSync(
        accountId: Long,
        identityGeneration: Long,
        serverStorageId: String,
        verifiedViewerId: String,
        rosterSync: AccountRosterSyncResult,
    ): AccountRoleBlockSyncAck = AccountRoleBlockSyncAck(false, LabyrinthAccountBlockPolicy.EMPTY,
        AccountRoleBlockSnapshotSummary(accountId, identityGeneration = identityGeneration))

    suspend fun loadAccountRoleBlockDetail(accountId: Long): AccountRoleBlockDetail = error("当前共享数据服务不支持角色配置")
    suspend fun updateAccountRoleBlockConfig(
        accountId: Long,
        thresholds: AccountRoleAutoBlockThresholds,
        manualOverrides: Map<String, AccountRoleManualOverride>,
        expectedIdentityGeneration: Long? = null,
        expectedNamespace: String? = null,
        expectedViewerId: String? = null,
    ): AccountRoleBlockDetail = error("当前共享数据服务不支持角色配置")

    suspend fun loadAccountRoleBlockSnapshot(accountId: Long): AccountRoleBlockSyncAck {
        val task = taskData(accountId)
        return AccountRoleBlockSyncAck(true, task.accountRoleBlockPolicy,
            task.accountRoleBlockSummary ?: AccountRoleBlockSnapshotSummary(accountId))
    }

    suspend fun loadAccountEffectiveRoleBlockPolicy(accountId: Long): LabyrinthAccountBlockPolicy =
        LabyrinthAccountBlockPolicy.EMPTY
}

/* Frozen wiring:
 * suspend SharedDataHost.start(directory: Path, startupUpdates: Boolean = true): SharedDataHost
 *   val endpoint: SharedDataEndpoint; val control: ControlSessionPort; suspend fun shutdown()
 * SharedDataClient(endpoint: SharedDataEndpoint): SharedDataAccess
 * DesktopAppGraph(..., sharedData: SharedDataAccess? = null, dataOnly: Boolean = false)
 * WorkerMain: SharedDataEndpoint.fromEnvironment() -> SharedDataClient -> Graph(sharedData=client)
 * Host owns its sole Graph(dataOnly=true); never create another Graph in the UI process.
 * Existing runtime GraphControlService.account.select(id) binds a shared account; does not
 * select it globally. Global pages use host.control and never a runtime account/strategy editor.
 * DesktopUxController.history should use graph.runHistory (one forwarding journal per runtime).
 */
