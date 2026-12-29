package com.landosol.toolbox.desktop.app.adapters.storage

import com.landosol.toolbox.core.config.AtomicConfigStore
import com.landosol.toolbox.desktop.app.control.AccountRoleBlockDetail
import com.landosol.toolbox.desktop.app.control.AccountRoleBlockSnapshotSummary
import com.landosol.toolbox.desktop.app.control.AccountRoleBlockSyncAck
import com.landosol.toolbox.desktop.app.control.accountServerKey
import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.protocol.bilibili.GameServer
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.Serializable

/** One instance per data owner. Workers reach this store through the shared host. */
class AccountRoleBlockStore(
    private val dataRoot: Path,
    private val databaseFile: () -> File? = { null },
    private val databaseVersion: () -> String? = { null },
    private val onRecovered: (Path) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val stores = mutableMapOf<Long, AtomicConfigStore<AccountState>>()
    private var catalogCache: Pair<CatalogKey, LabyrinthNpcCatalog>? = null

    @Synchronized
    internal fun snapshot(accountId: Long): AccountRoleBlockSyncAck = snapshot(store(accountId).state.value, accepted = true)

    @Synchronized
    fun loadDetail(accountId: Long): AccountRoleBlockDetail = detail(store(accountId).state.value)

    @Synchronized
    fun updateConfig(
        accountId: Long,
        thresholds: AccountRoleAutoBlockThresholds,
        manualOverrides: Map<String, AccountRoleManualOverride>,
        expectedIdentityGeneration: Long? = null,
        expectedNamespace: String? = null,
        expectedViewerId: String? = null,
    ): AccountRoleBlockDetail {
        val state = store(accountId).update { current ->
            check(!current.reverificationRequired) { "账号凭证已变更，请先重新同步练度再保存" }
            if (expectedIdentityGeneration != null || expectedNamespace != null || expectedViewerId != null) {
                check(current.identityGeneration == expectedIdentityGeneration &&
                    current.activeNamespace == expectedNamespace && current.activeViewerId == expectedViewerId) {
                    "账号身份已变更，请重新核对角色屏蔽设置后再保存"
                }
            }
            current.withProfile(current.profile.copy(thresholds = thresholds, manualOverrides = normalizeOverrides(manualOverrides)))
        }
        return detail(state)
    }

    @Synchronized
    fun requireReverification(accountId: Long) {
        store(accountId).update {
            it.copy(
                identityGeneration = it.identityGeneration + 1,
                revision = it.revision + 1,
                reverificationRequired = true,
            )
        }
    }

    @Synchronized
    fun reportSync(
        accountId: Long,
        identityGeneration: Long,
        serverStorageId: String,
        verifiedViewerId: String,
        rosterSync: AccountRosterSyncResult,
    ): AccountRoleBlockSyncAck {
        val store = store(accountId)
        val before = store.state.value
        if (before.identityGeneration != identityGeneration) return snapshot(before, accepted = false)

        val namespace = accountServerKey(requireNotNull(GameServer.fromStorageId(serverStorageId)) { "账号服务器无效" })
        val viewerId = requireNotNull(verifiedViewerId.toLongOrNull()?.takeIf { it > 0 }) { "服务端 UID 无效" }
        val sync = rosterSync.forRoleBlockWriteback(viewerId)
        val attemptedAt = clock()
        var accepted = false
        val state = store.update { current ->
            if (current.identityGeneration != identityGeneration) return@update current
            accepted = true
            val key = "$namespace:$viewerId"
            val previous = current.profiles[key] ?: if (current.profileKey == null) current.initialProfile else IdentityProfile()
            current.copy(
                activeNamespace = namespace,
                activeViewerId = viewerId.toString(),
                reverificationRequired = false,
                initialProfile = IdentityProfile(),
            ).withProfile(previous.copy(
                rosterSummary = sync.summary ?: previous.rosterSummary,
                lastSyncStatus = sync.status,
                lastSyncAttemptAtEpochMs = attemptedAt,
                lastSuccessfulSyncAtEpochMs = if (sync.isComplete) attemptedAt else previous.lastSuccessfulSyncAtEpochMs,
                lastSyncErrorSummary = sync.message,
            ))
        }
        return snapshot(state, accepted)
    }

    @Synchronized
    fun delete(accountId: Long) {
        Files.deleteIfExists(file(accountId))
        stores.remove(accountId)
    }

    private fun file(accountId: Long): Path {
        require(accountId > 0) { "账号无效" }
        return dataRoot.resolve("account-role-blocking/account-$accountId.json")
    }

    private fun store(accountId: Long) = stores.getOrPut(accountId) {
        AtomicConfigStore(file(accountId), AccountState.serializer(), { AccountState(accountId) },
            validate = { require(it.accountId == accountId) { "角色配置账号不匹配" } }, onRecovered = onRecovered)
    }

    private fun snapshot(state: AccountState, accepted: Boolean): AccountRoleBlockSyncAck {
        val detail = detail(state)
        return AccountRoleBlockSyncAck(accepted, detail.policy, detail.summary)
    }

    private fun detail(state: AccountState): AccountRoleBlockDetail {
        val profile = state.profile
        val catalog = catalog()
        val evaluated = evaluateAccountRoleBlocking(catalog, profile.rosterSummary, profile.thresholds, profile.manualOverrides)
        val evaluation = if (state.reverificationRequired) evaluated.copy(
            detailsByCharacterId = evaluated.detailsByCharacterId.mapValues { (_, role) -> role.copy(effectiveBlocked = false) },
            effectiveBlockedCharacterIds = emptySet(),
        ) else evaluated
        val policy = LabyrinthAccountBlockPolicy.from(state.accountId, state.revision, evaluation.effectiveBlockedCharacterIds)
        val summary = AccountRoleBlockSnapshotSummary(
            accountId = state.accountId,
            revision = state.revision,
            identityGeneration = state.identityGeneration,
            syncStatus = profile.lastSyncStatus,
            lastSyncAttemptAtEpochMs = profile.lastSyncAttemptAtEpochMs,
            lastSuccessfulSyncAtEpochMs = profile.lastSuccessfulSyncAtEpochMs,
            lastSyncErrorSummary = profile.lastSyncErrorSummary,
            ownedCount = profile.rosterSummary?.ownedUnits?.size ?: 0,
            effectiveBlockedCount = policy.blockedCharacterIds.size,
            autoBlockedCount = evaluation.autoBlockedCharacterIds.size,
            manualBlockedCount = profile.manualOverrides.count { it.value == AccountRoleManualOverride.FORCE_BLOCK },
            manualAllowedCount = profile.manualOverrides.count { it.value == AccountRoleManualOverride.FORCE_ALLOW },
            reverificationRequired = state.reverificationRequired,
            activeViewerId = state.activeViewerId,
            activeNamespace = state.activeNamespace,
        )
        return AccountRoleBlockDetail(state.accountId, summary, profile.thresholds, profile.manualOverrides,
            profile.rosterSummary, evaluation, policy, catalog.sourceDbVersion, catalog.units.size, catalog.units)
    }

    private fun catalog(): LabyrinthNpcCatalog {
        val file = databaseFile()
        val key = file?.let { CatalogKey(it.absolutePath, it.lastModified(), it.length(), databaseVersion()) }
            ?: return LabyrinthNpcCatalogLoader.loadBundled().also { catalogCache = null }
        catalogCache?.takeIf { it.first == key }?.let { return it.second }
        return LabyrinthNpcCatalogLoader.loadWithOptionalSqliteOverlay(file, key.version)
            .also { catalogCache = key to it }
    }

    private data class CatalogKey(val path: String, val modified: Long, val size: Long, val version: String?)

    @Serializable
    private data class AccountState(
        val accountId: Long,
        val identityGeneration: Long = 0L,
        val activeNamespace: String? = null,
        val activeViewerId: String? = null,
        val reverificationRequired: Boolean = false,
        val revision: Long = 0L,
        val profiles: Map<String, IdentityProfile> = emptyMap(),
        val initialProfile: IdentityProfile = IdentityProfile(),
    ) {
        // The active profile also lives in the map, so switching identities never copies another viewer's settings.
        val profileKey: String? get() = activeNamespace?.let { namespace -> activeViewerId?.let { "$namespace:$it" } }
        val profile: IdentityProfile get() = profileKey?.let(profiles::get) ?: initialProfile

        fun withProfile(value: IdentityProfile): AccountState {
            val key = profileKey ?: return copy(initialProfile = value, revision = revision + 1)
            return copy(profiles = profiles + (key to value), revision = revision + 1)
        }
    }

    @Serializable
    private data class IdentityProfile(
        val rosterSummary: AccountRosterSummary? = null,
        val lastSyncStatus: AccountRosterSyncStatus? = null,
        val lastSyncAttemptAtEpochMs: Long? = null,
        val lastSuccessfulSyncAtEpochMs: Long? = null,
        val lastSyncErrorSummary: String? = null,
        val thresholds: AccountRoleAutoBlockThresholds = AccountRoleAutoBlockThresholds(),
        val manualOverrides: Map<String, AccountRoleManualOverride> = emptyMap(),
    )
}

private val roleIdPattern = Regex("[1-9][0-9]{3}")

private fun normalizeOverrides(values: Map<String, AccountRoleManualOverride>): Map<String, AccountRoleManualOverride> {
    val knownIds = LabyrinthNpcCatalogLoader.loadBundled().canonicalCharacterIds
    return buildMap {
        for ((raw, value) in values) {
            val id = raw.trim()
            require(roleIdPattern.matches(id)) { "角色编号必须为四位数字" }
            val canonical = normalizeLabyrinthUnitId(id.toLong() * 100 + 1, knownIds)?.canonicalCharacterId ?: id
            if (id == canonical || canonical !in this) put(canonical, value)
        }
    }.filterValues { it != AccountRoleManualOverride.FOLLOW_AUTO }
}

/** Project the typed result before IPC and again at the persistence boundary. */
internal fun AccountRosterSyncResult.forRoleBlockWriteback(viewerId: Long?): AccountRosterSyncResult {
    val valid = summary?.takeIf { isComplete && it.ownedUnits.isNotEmpty() &&
        (it.viewerId == null || it.viewerId == viewerId) &&
        it.ownedUnits.all { (id, unit) -> roleIdPattern.matches(id) && unit.characterId == id }
    }
    if (valid != null) return AccountRosterSyncResult(AccountRosterSyncStatus.SYNCED, valid.copy(viewerId = viewerId))
    val safeStatus = if (status == AccountRosterSyncStatus.SYNCED) AccountRosterSyncStatus.EMPTY_OR_MALFORMED else status
    val error = when (safeStatus) {
        AccountRosterSyncStatus.ABSENT -> "服务端未返回角色列表"
        AccountRosterSyncStatus.EMPTY_OR_MALFORMED -> "角色列表为空或格式无效"
        AccountRosterSyncStatus.REQUEST_FAILED -> "角色列表请求失败"
        AccountRosterSyncStatus.SYNCED -> null
    }
    return AccountRosterSyncResult(safeStatus, message = error)
}
