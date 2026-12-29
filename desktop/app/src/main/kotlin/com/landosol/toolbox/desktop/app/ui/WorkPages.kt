package com.landosol.toolbox.desktop.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.landosol.toolbox.account.*
import com.landosol.toolbox.desktop.app.control.*
import com.landosol.toolbox.desktop.device.DeviceConnectionState
import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.protocol.bilibili.GameServer
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccountsPage(
    graph: ControlSessionUi,
    bindings: Map<Long, List<String>> = emptyMap(),
    shared: Boolean = false,
    devices: List<ManagedDeviceUi> = emptyList(),
    onBindDeviceAccount: ((sessionId: String, accountId: Long?) -> Unit)? = null,
    onOpenRun: ((sessionId: String) -> Unit)? = null,
    initialFocusAccountId: Long? = null,
) {
    val busy = LocalTaskBusy.current
    val vm = graph.accounts
    val state by vm.uiState.collectAsState()
    val roleBlocking = LocalAccountRoleBlocking.current
    var roleBlockingDirty by remember { mutableStateOf(false) }
    ReportControlDirty("account", vm.dirty || roleBlockingDirty)
    val navigation=LocalNavigationGuard.current
    var pendingExit by remember{mutableStateOf<(() -> Unit)?>(null)}
    fun requestExit(next: () -> Unit) {
        if (vm.dirty || roleBlockingDirty) pendingExit = next else next()
    }
    SideEffect { navigation.intercept = ::requestExit }
    DisposableEffect(navigation){onDispose{navigation.intercept=null}}
    val credentials by graph.ux.credentials.collectAsState()
    val connection by graph.device.state.collectAsState()
    var focusId by remember { mutableStateOf(initialFocusAccountId) }
    val focus = state.accounts.firstOrNull { it.id == focusId } ?: state.accounts.firstOrNull { it.isSelected } ?: state.accounts.firstOrNull()
    LaunchedEffect(initialFocusAccountId) {
        if (initialFocusAccountId != null && initialFocusAccountId != focus?.id && state.editor == null) {
            requestExit { focusId = initialFocusAccountId }
        }
    }
    val sessionDevices = devices.filter { it.sessionId != null && it.connected }
    val snapshot by graph.identityStore.state.collectAsState()
    PageBody("账号库", "在当前 Windows 用户下加密保存凭据。选择账号后，任务按需登录。") {
        if(busy)Message("任务运行中，停止后可新增、切换或修改账号；编辑草稿仍可取消。")
        if (shared) Message(
            when {
                onBindDeviceAccount == null -> "所有设备共用此账号库。可在设备页为各设备绑定账号。"
                sessionDevices.isEmpty() -> "所有设备共用此账号库。请先在设备页连接设备，再为设备绑定账号。"
                else -> "所有设备共用此账号库。绑定只选择助手使用的凭据，游戏客户端的登录账号不会切换。"
            },
        )
        else Message(snapshot?.let { "设备画像：${it.brand} ${it.model} · ${DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it.capturedAtMillis))}${if (connection is DeviceConnectionState.Ready) "（当前设备）" else "（上次连接设备）"}" }
            ?: "尚未读取模拟器设备信息，请先在“设备”页连接模拟器。账号可以先添加，登录需要设备画像。")
        if (state.editor == null) Message(state.message, vm::dismissMessage)
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Column(Modifier.width(230.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Button(shape=MaterialTheme.shapes.small,onClick = { if(!graph.busy) requestExit { vm.openNewAccount() } }, enabled = !state.isWorking && !busy && state.editor == null, modifier = Modifier.fillMaxWidth()) { Text("+ 新增账号") }
                if (state.accounts.isEmpty()) Text("还没有账号", Modifier.padding(12.dp), color = Muted)
                state.accounts.forEach { account ->
                    Surface(onClick = { if (account.id != focus?.id) requestExit { focusId = account.id } }, enabled = state.editor == null && !state.isWorking,
                        color = if (focus?.id == account.id) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, if (focus?.id == account.id) Accent else Line)) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(account.alias, fontWeight = FontWeight.SemiBold)
                            Text(account.serverName, color = Muted, fontSize = 12.5.sp)
                            if(shared)bindings[account.id]?.let{Text("绑定：${it.joinToString("、")}",color=Accent,fontSize=12.5.sp)}
                            else if (account.isSelected) Text("当前账号", color = Accent, fontSize = 12.5.sp)
                            if(account.gameUid.isNullOrBlank())Text("UID 未填",color=Muted,style=MaterialTheme.typography.bodySmall)
                            if(credentials[account.id]==false)Text("缺凭据 · 请编辑重新填写",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                val editor = state.editor
                if (editor != null) AccountEditor(editor, state, vm,graph)
                else if (focus != null) Panel(focus.alias) {
                    Detail("服务器", focus.serverName)
                    Detail("游戏 UID", focus.gameUid ?: "未填写")
                    Detail(if(shared)"绑定设备" else "状态", if(shared)bindings[focus.id]?.joinToString("、") ?: "未绑定" else if (focus.isSelected) "当前任务账号" else "未选中")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (shared && sessionDevices.isNotEmpty() && onBindDeviceAccount != null) {
                            AccountDeviceBindingMenu(focus.id, state.accounts, sessionDevices, onBindDeviceAccount)
                        }
                        if (shared && onOpenRun != null) {
                            val boundSessions = devices.filter { it.sessionId != null && it.boundAccountId == focus.id }
                            val target = boundSessions.firstOrNull { it.connected } ?: boundSessions.firstOrNull()
                            target?.sessionId?.let { sessionId ->
                                TextButton(onClick = { onOpenRun(sessionId) }) { Text("打开运行页 →") }
                            }
                        }
                        if (!shared&&!focus.isSelected) Button(shape=MaterialTheme.shapes.small,onClick = { if(!graph.busy)vm.selectAccount(focus.id) }, enabled = !state.isWorking && !busy) { Text("设为当前") }
                        OutlinedButton(shape=MaterialTheme.shapes.small,onClick = { if(!graph.busy) requestExit { vm.openEditAccount(focus.id) } }, enabled = !state.isWorking && !busy) { Text("编辑") }
                        TextButton(onClick = { if(!graph.busy)vm.requestDelete(focus) }, enabled = !state.isWorking && !busy) { Text("删除", color = MaterialTheme.colorScheme.error) }
                    }
                    if (!shared) Text("“设为当前”只选择助手使用的凭据，不会切换游戏客户端中的账号。", color = Muted, fontSize = 12.5.sp)
                    if (roleBlocking != null) key(focus.id) {
                        AccountRoleBlockingPanel(focus.id, roleBlocking) { roleBlockingDirty = it }
                    }
                } else Panel("添加你的第一个账号") { Text("选择服务器并填写账号资料。渠道服使用 uid 与 access_key，B 服使用登录账号与密码。", color = Muted) }
            }
        }
    }
    if(pendingExit!=null&&LocalControlVisible.current)AlertDialog(onDismissRequest={pendingExit=null},title={Text("放弃未保存的账号修改？")},text={Text(if (roleBlockingDirty) "角色屏蔽设置尚未保存。" else "账号草稿尚未保存。")},confirmButton={TextButton(onClick={if (vm.dirty) vm.dismissEditor();val next=pendingExit;pendingExit=null;next?.invoke()}){Text("放弃修改")}},dismissButton={TextButton(onClick={pendingExit=null}){Text("继续编辑")}})
    state.deleteCandidate?.takeIf{LocalControlVisible.current}?.let { account -> AlertDialog(onDismissRequest = vm::dismissDelete,
        title = { Text("删除账号") }, text = { Column { Text("确定删除“${account.alias}”吗？账号元数据和本地加密凭据都会删除，此操作不可撤销。"); state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) } } },
        confirmButton = { TextButton(onClick = {if(!graph.busy)vm.confirmDelete()}, enabled = !state.isWorking && !busy) { Text("删除") } },
        dismissButton = { TextButton(onClick = vm::dismissDelete, enabled = !state.isWorking) { Text("取消") } }) }
}

@Composable
private fun AccountDeviceBindingMenu(
    accountId: Long,
    accounts: List<AccountListItem>,
    devices: List<ManagedDeviceUi>,
    onBind: (String, Long?) -> Unit,
) {
    var expanded by remember(accountId) { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, shape = MaterialTheme.shapes.small) { Text("绑定到设备 ▾") }
        DropdownMenu(expanded && LocalControlVisible.current, onDismissRequest = { expanded = false }) {
            devices.forEach { device ->
                val boundHere = device.boundAccountId == accountId
                val state = when {
                    boundHere -> "已绑定此账号"
                    device.boundAccountId == null -> "未绑定"
                    else -> accounts.firstOrNull { it.id == device.boundAccountId }?.let { "已绑定 ${it.alias}" }
                        ?: "已绑定其他账号"
                }
                val action = when {
                    device.busy -> "运行中"
                    boundHere -> "解除绑定"
                    else -> "绑定"
                }
                DropdownMenuItem(
                    text = { Text("${device.name} · $state · $action") },
                    enabled = !device.busy,
                    onClick = {
                        expanded = false
                        onBind(checkNotNull(device.sessionId), if (boundHere) null else accountId)
                    },
                )
            }
        }
    }
}

@Composable private fun AccountEditor(editor: AccountEditorState, state: AccountUiState, vm: ControlSessionUi.AccountsView,graph:ControlSessionUi) {
    val editable = !state.isWorking && !LocalTaskBusy.current
    var servers by remember { mutableStateOf(false) }
    Panel(if (editor.isEditing) "编辑账号" else "新增账号") {
        Box {
            OutlinedButton(shape=MaterialTheme.shapes.small,onClick = { servers = true }, enabled = editable) { Text("服务器：${editor.server?.displayName ?: "请选择"}") }
            DropdownMenu(expanded = servers && LocalControlVisible.current, onDismissRequest = { servers = false }) {
                GameServer.entries.forEach { server -> DropdownMenuItem(text = { Text(server.displayName) }, enabled = editable, onClick = { servers = false; vm.updateEditor { it.copy(server = server) } }) }
            }
        }
        if (editor.serverChanged) Text("更换服务器后需重新填写密码，该账号已有的登录会话会失效", color = MaterialTheme.colorScheme.error, fontSize = 12.5.sp)
        else if (editor.server?.isChannelServer == true) Text("渠道服登录账号填 uid，密码填 access_key。", color = Muted, fontSize = 12.5.sp)
        OutlinedTextField(editor.alias, { value -> if(!graph.busy) vm.updateEditor { it.copy(alias = value) } }, label = { Text("账号名称") }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(editor.loginId, { value -> if(!graph.busy) vm.updateEditor { it.copy(loginId = value) } }, label = { Text(if (editor.server?.isChannelServer == true) "登录账号（uid）" else "登录账号") }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
        val passwordName = if (editor.server?.isChannelServer == true) "密码（access_key）" else "密码"
        OutlinedTextField(editor.password, { value -> if(!graph.busy) vm.updateEditor { it.copy(password = value) } }, label = { Text(if (editor.serverChanged) "新$passwordName（更换服务器必填）" else if (editor.isEditing) "新$passwordName（留空不修改）" else passwordName) },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(editor.gameUid, { value -> if(!graph.busy) vm.updateEditor { it.copy(gameUid = value) } }, label = { Text("游戏 UID（可选）") }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
        state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.isWorking) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(shape=MaterialTheme.shapes.small,onClick = {if(!graph.busy)vm.saveEditor()}, enabled = editable) { Text("保存账号") }
            OutlinedButton(shape=MaterialTheme.shapes.small,onClick = vm::dismissEditor, enabled = !state.isWorking) { Text("取消") }
        }
    }
}
