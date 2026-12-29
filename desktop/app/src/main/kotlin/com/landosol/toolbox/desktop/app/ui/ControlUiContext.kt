package com.landosol.toolbox.desktop.app.ui

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import com.landosol.toolbox.account.AccountListItem
import com.landosol.toolbox.desktop.app.control.AccountRoleBlockSnapshotSummary
import com.landosol.toolbox.desktop.app.control.ControlSnapshot
import com.landosol.toolbox.desktop.app.control.SharedSupervisorModel
import com.landosol.toolbox.desktop.app.control.accountRoleBlockSummary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject

internal val LocalControlVisible=staticCompositionLocalOf{true}
internal val LocalControlDirty=staticCompositionLocalOf<(String,Boolean)->Unit>{{_,_->}}
internal data class ControlKeyActions(val start:()->Unit,val pause:()->Unit,val stop:()->Unit,val search:()->Unit)
internal val LocalControlKeyActions=staticCompositionLocalOf<(ControlKeyActions)->Unit>{{}}
internal val LocalBoundRunAccountId = staticCompositionLocalOf<Long?> { null }
internal val LocalAccountRoleBlocking = staticCompositionLocalOf<AccountRoleBlockingUi?> { null }
internal val LocalRunAccountBinding = staticCompositionLocalOf<RunAccountBindingUi?> { null }

internal data class RunAccountBindingUi(
    val sessionId: String,
    val deviceId: String,
    val deviceName: String,
    val connected: Boolean,
    val boundAccountId: Long?,
    val accounts: List<AccountListItem>,
    val canChangeBinding: Boolean,
    val onBindAccount: (Long?) -> Unit,
    val onOpenAccounts: (Long?) -> Unit,
)

internal fun Flow<JsonObject>.roleBlockSummaries() = this
    .distinctUntilChangedBy { it["accountRoleBlockSummary"] }
    .map { ControlSnapshot(it).accountRoleBlockSummary }

internal class AccountRoleBlockingUi(val supervisor: SharedSupervisorModel) {
    private val refreshes = mutableStateMapOf<Long, Int>()

    fun refreshCount(accountId: Long) = refreshes[accountId] ?: 0

    fun refresh(accountId: Long) {
        refreshes[accountId] = refreshCount(accountId) + 1
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun workerSummaries(accountId: Long) = supervisor.sessions
        .map { sessions -> sessions.filter { it.boundAccountId == accountId }.map { it.link } }
        .distinctUntilChanged()
        .flatMapLatest { links ->
            if (links.isEmpty()) flowOf(emptyList<AccountRoleBlockSnapshotSummary>())
            else combine(links.map { link ->
                link.snapshots.roleBlockSummaries().map { it?.takeIf { summary -> summary.accountId == accountId } }
            }) { summaries -> summaries.filterNotNull() }
        }
        .distinctUntilChanged()
}

