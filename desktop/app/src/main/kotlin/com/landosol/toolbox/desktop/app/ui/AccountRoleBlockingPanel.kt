package com.landosol.toolbox.desktop.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.landosol.toolbox.desktop.app.control.AccountRoleBlockDetail
import com.landosol.toolbox.labyrinth.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class RoleMinimum(
    val label: String,
    val placeholder: String,
    val read: (AccountRoleAutoBlockThresholds) -> Int?,
) {
    LEVEL("最低等级", "如 320", AccountRoleAutoBlockThresholds::minLevel),
    RANK("最低 Rank", "如 34", AccountRoleAutoBlockThresholds::minRank),
    RARITY("最低星级", "如 3", AccountRoleAutoBlockThresholds::minRarity),
    UNIQUE_1("专武 1 最低等级", "不限，如 30", AccountRoleAutoBlockThresholds::minUniqueEquip1Level),
    UNIQUE_2("专武 2 最低星级（0～5）", "不限，0=刚解锁", AccountRoleAutoBlockThresholds::minUniqueEquip2Level),
}

private enum class RoleBlockPreset(val label: String, val thresholds: AccountRoleAutoBlockThresholds) {
    RENTAL("仅屏蔽 320 租借", AccountRoleAutoBlockThresholds(blockUnownedRental = true)),
    RENTAL_UNIQUE_1(
        "320 租借 + 未开专1（推荐）",
        AccountRoleAutoBlockThresholds(blockUnownedRental = true, requireUniqueEquip1 = true),
    ),
    RENTAL_MINIMUMS(
        "320 租借 + 低于 Lv320/R34/专1",
        AccountRoleAutoBlockThresholds(blockUnownedRental = true, minLevel = 320, minRank = 34, requireUniqueEquip1 = true),
    ),
    CLEAR("清空自动条件", AccountRoleAutoBlockThresholds()),
}

private fun AccountRoleAutoBlockThresholds.minimumInputs() =
    RoleMinimum.entries.associateWith { it.read(this)?.toString().orEmpty() }

private data class RoleBlockDraft(
    val toggles: AccountRoleAutoBlockThresholds,
    val minimums: Map<RoleMinimum, String>,
    val overrides: Map<String, AccountRoleManualOverride>,
    val expectedIdentityGeneration: Long,
    val expectedNamespace: String?,
    val expectedViewerId: String?,
) {
    fun isInvalid(field: RoleMinimum): Boolean {
        val value = minimums.getValue(field).trim()
        return value.isNotEmpty() && value.toIntOrNull()?.let { it >= 0 } != true
    }

    fun previewThresholds(): AccountRoleAutoBlockThresholds {
        fun number(field: RoleMinimum) = if (isInvalid(field)) field.read(toggles) else minimums.getValue(field).trim().toIntOrNull()
        return toggles.copy(
            minLevel = number(RoleMinimum.LEVEL),
            minRank = number(RoleMinimum.RANK),
            minRarity = number(RoleMinimum.RARITY),
            minUniqueEquip1Level = number(RoleMinimum.UNIQUE_1),
            minUniqueEquip2Level = number(RoleMinimum.UNIQUE_2),
        )
    }

    fun withPreset(preset: AccountRoleAutoBlockThresholds) = copy(
        toggles = toggles.copy(
            blockUnownedRental = preset.blockUnownedRental,
            requireUniqueEquip1 = preset.requireUniqueEquip1,
            requireUniqueEquip2 = preset.requireUniqueEquip2,
        ),
        minimums = preset.minimumInputs(),
    )
}

private fun AccountRoleBlockDetail.toDraft() = RoleBlockDraft(
    thresholds,
    thresholds.minimumInputs(),
    manualOverrides,
    summary.identityGeneration,
    summary.activeNamespace,
    summary.activeViewerId,
)

private enum class RoleBlockFilter(val label: String) {
    ALL("全部"),
    BLOCKED("生效屏蔽"),
    AUTO("自动命中"),
    MANUAL("手动设置"),
    NPC("未持有或NPC提示"),
}

private val roleSyncTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccountRoleBlockingPanel(
    accountId: Long,
    context: AccountRoleBlockingUi,
    inRunDialog: Boolean = false,
    onDirtyChange: (Boolean) -> Unit,
) {
    val supervisor = context.supervisor
    val devices by supervisor.devices.collectAsState()
    val bound = devices.filter { it.boundAccountId == accountId && it.sessionId != null }
    val syncDevice = bound.firstOrNull { it.connected && !it.busy } ?: bound.firstOrNull { it.connected } ?: bound.firstOrNull()
    val workerSummaries = remember(context, accountId) { context.workerSummaries(accountId) }
    val updates by workerSummaries.collectAsState(initial = emptyList())
    val refresh = context.refreshCount(accountId)
    val visible = LocalControlVisible.current
    val scope = rememberCoroutineScope()
    var detail by remember(accountId) { mutableStateOf<AccountRoleBlockDetail?>(null) }
    var draft by remember(accountId) { mutableStateOf<RoleBlockDraft?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, StatusTone>?>(null) }
    var saving by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    val savedDraft = remember(detail) { detail?.toDraft() }
    val dirty = draft != savedDraft
    SideEffect { onDirtyChange(dirty) }
    val reportDirty by rememberUpdatedState(onDirtyChange)
    DisposableEffect(Unit) { onDispose { reportDirty(false) } }

    LaunchedEffect(context, accountId, updates, refresh, visible, saving, syncing) {
        if (!visible || saving || syncing) return@LaunchedEffect
        loadError = null
        try {
            val loaded = supervisor.loadAccountRoleBlockDetail(accountId)
            val previous = detail?.summary
            val next = loaded.summary
            if (previous == null || previous.identityGeneration != next.identityGeneration ||
                previous.activeNamespace != next.activeNamespace || previous.activeViewerId != next.activeViewerId ||
                previous.reverificationRequired != next.reverificationRequired || draft == detail?.toDraft()) {
                draft = loaded.toDraft()
            }
            detail = loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            loadError = "读取角色练度与屏蔽失败：${failure.message ?: "请重试"}"
        }
    }

    Panel("角色练度与屏蔽") {
        val loaded = detail
        val current = draft
        Text(
            "被屏蔽的角色不会进入战斗编组，但加入迷宫后仍照常计算收集分与人数遗物（50001/50010）；未同步练度前，自动规则不会误封角色。",
            style = MaterialTheme.typography.bodySmall,
            color = Muted,
        )
        if (!inRunDialog) FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                modifier = Modifier.align(Alignment.CenterVertically),
                enabled = syncDevice?.connected == true && !syncDevice.busy && !syncing && !saving,
                onClick = {
                    val device = checkNotNull(syncDevice)
                    syncing = true
                    feedback = null
                    scope.launch {
                        try {
                            check(supervisor.sessions.value.any { it.deviceId == device.id && it.boundAccountId == accountId }) {
                                "设备绑定已变更，请重新选择账号"
                            }
                            supervisor.syncAccountRoster(device.id)
                            feedback = "已向 ${device.name} 请求同步。如需验证码，请在该设备的运行页完成验证。" to StatusTone.INFO
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            feedback = "同步练度失败：${failure.message ?: "请重试"}" to StatusTone.ERROR
                        } finally {
                            context.refresh(accountId)
                            syncing = false
                        }
                    }
                },
                shape = MaterialTheme.shapes.small,
            ) { Text(if (syncing) "正在同步练度…" else "同步练度") }
            Text(
                syncDevice?.let { "同步设备：${it.name}" } ?: "请先将该账号绑定到运行设备后再同步练度",
                modifier = Modifier.align(Alignment.CenterVertically),
                color = Muted,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        loadError?.let {
            Message(it, tone = StatusTone.ERROR)
            TextButton(onClick = { context.refresh(accountId) }) { Text("重新读取") }
        }
        feedback?.let { (message, tone) -> Message(message, onDismiss = { feedback = null }, tone = tone) }
        if (loaded == null || current == null) {
            if (loadError == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Panel
        }

        val summary = loaded.summary
        Text(
            summary.lastSuccessfulSyncAtEpochMs?.let { "上次成功同步：${roleSyncTimeFormat.format(Instant.ofEpochMilli(it))}" }
                ?: if (summary.reverificationRequired) "尚未同步练度" else "尚未同步练度，仅生效手动设置",
            style = MaterialTheme.typography.bodySmall,
            color = Muted,
        )
        if (summary.reverificationRequired) {
            Message("账号凭证已变更，请先同步练度再保存。角色屏蔽暂缓生效。", tone = StatusTone.WARN)
        }
        summary.lastSyncErrorSummary?.takeIf { it.isNotBlank() }?.let { Message(it, tone = StatusTone.WARN) }

        val thresholds = remember(current) { current.previewThresholds() }
        // NPC template hints come from the shared catalog and are independent of the draft rules.
        val catalog = remember(loaded.catalogSourceDbVersion, loaded.catalogUnits) {
            LabyrinthNpcCatalog(sourceDbVersion = loaded.catalogSourceDbVersion, enhanceTemplates = emptyList(), units = loaded.catalogUnits)
        }
        val evaluation = remember(loaded, catalog, thresholds, current.overrides, dirty) {
            if (dirty) evaluateAccountRoleBlocking(catalog, loaded.rosterSummary, thresholds, current.overrides)
            else loaded.evaluation
        }
        val effectiveCount = if (summary.reverificationRequired) 0 else evaluation.effectiveBlockedCharacterIds.size
        val manualBlocks = remember(current.overrides) { current.overrides.values.count { it == AccountRoleManualOverride.FORCE_BLOCK } }
        val manualAllows = remember(current.overrides) { current.overrides.values.count { it == AccountRoleManualOverride.FORCE_ALLOW } }
        Text(
            "已持有 ${summary.ownedCount} 人 · 生效屏蔽 $effectiveCount 人（自动命中 ${evaluation.autoBlockedCharacterIds.size} / 手动屏蔽 $manualBlocks / 手动放行 $manualAllows）",
            style = MaterialTheme.typography.bodySmall,
        )
        val reasonBreakdown = remember(evaluation) {
            AccountRoleAutoBlockReason.entries.mapNotNull { reason ->
                val count = evaluation.detailsByCharacterId.values.count { reason in it.autoReasons }
                if (count > 0) "${reason.label} $count 人" else null
            }.joinToString(" · ")
        }
        if (reasonBreakdown.isNotEmpty()) {
            Text("自动命中构成：$reasonBreakdown", color = Muted, style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider(color = Line)
        fun edit(updated: RoleBlockDraft) {
            draft = updated
            feedback = null
        }
        val invalid = RoleMinimum.entries.any(current::isInvalid)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RoleBlockPreset.entries.forEach { preset ->
                FilterChip(
                    selected = !invalid && thresholds == preset.thresholds,
                    onClick = { edit(current.withPreset(preset.thresholds)) },
                    label = { Text(preset.label) },
                    enabled = !saving,
                )
            }
        }
        RoleBlockThresholdFields(current, enabled = !saving, uniqueEquip2Count = loaded.catalogUnits.count { it.hasUniqueEquip2 }, onChange = ::edit)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                enabled = dirty && !invalid && !saving && !syncing && !summary.reverificationRequired,
                shape = MaterialTheme.shapes.small,
                onClick = {
                    saving = true
                    feedback = null
                    scope.launch {
                        try {
                            val saved = supervisor.updateAccountRoleBlockConfig(
                                accountId, thresholds, current.overrides,
                                current.expectedIdentityGeneration, current.expectedNamespace, current.expectedViewerId,
                            )
                            detail = saved
                            draft = saved.toDraft()
                            context.refresh(accountId)
                            feedback = "已保存角色屏蔽设置" to StatusTone.OK
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            feedback = "保存角色屏蔽设置失败：${failure.message ?: "请重试"}" to StatusTone.ERROR
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text(if (saving) "正在保存…" else "保存角色屏蔽设置") }
            if (dirty) StatusBadge("未保存 · 草稿预览", tone = StatusTone.WARN)
        }
        if (invalid) {
            Text("最低值须填写非负整数或留空。无效项暂按已保存的数值预览。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        HorizontalDivider(color = Line)

        RoleBlockList(loaded, evaluation, enabled = !saving) { id, override ->
            val overrides = if (override == AccountRoleManualOverride.FOLLOW_AUTO) current.overrides - id else current.overrides + (id to override)
            edit(current.copy(overrides = overrides))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoleBlockThresholdFields(
    draft: RoleBlockDraft,
    enabled: Boolean,
    uniqueEquip2Count: Int,
    onChange: (RoleBlockDraft) -> Unit,
) {
    val toggles = draft.toggles
    val hintStyle = MaterialTheme.typography.bodySmall
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("① 系统租借角色", style = MaterialTheme.typography.titleSmall)
        RoleBlockToggle("自动屏蔽未持有角色（系统 320 级租借）", toggles.blockUnownedRental, enabled) {
            onChange(draft.copy(toggles = toggles.copy(blockUnownedRental = it)))
        }
        Text("未抽到的角色进迷宫会被系统替换为 320 级 / R34 租借 NPC", color = Muted, style = hintStyle)
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("② 已持有角色练度门槛", style = MaterialTheme.typography.titleSmall)
        Text("任一项低于门槛即自动屏蔽。留空表示不限，等于门槛算达标。", color = Muted, style = hintStyle)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (field in listOf(RoleMinimum.LEVEL, RoleMinimum.RANK, RoleMinimum.RARITY)) {
                RoleBlockMinimumField(field, draft, enabled, onChange = onChange)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("③ 专属武器门槛", style = MaterialTheme.typography.titleSmall)
        Text("仅对国服已实装该专武的角色生效，本来没有专武的角色不会被误封。", color = Muted, style = hintStyle)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoleBlockToggle("要求已开专武 1", toggles.requireUniqueEquip1, enabled, Modifier.align(Alignment.CenterVertically)) {
                onChange(draft.copy(toggles = toggles.copy(requireUniqueEquip1 = it)))
            }
            RoleBlockMinimumField(RoleMinimum.UNIQUE_1, draft, enabled, onChange = onChange)
        }
        Text("填了最低等级时，未开专武 1 的角色也会被屏蔽。", color = Muted, style = hintStyle)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoleBlockToggle("要求已开专武 2（慎开）", toggles.requireUniqueEquip2, enabled, Modifier.align(Alignment.CenterVertically)) {
                onChange(draft.copy(toggles = toggles.copy(requireUniqueEquip2 = it)))
            }
            RoleBlockMinimumField(RoleMinimum.UNIQUE_2, draft, enabled, Modifier.width(204.dp), onChange)
        }
        Text(
            "仅 $uniqueEquip2Count 名角色有专武 2，多数角色不开专武 2 也能正常上场，建议按需开启或单角色手动屏蔽。填写最低星级也会屏蔽未开的角色。",
            color = Muted,
            style = hintStyle,
        )
    }
}

@Composable
private fun RoleBlockToggle(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onChange: (Boolean) -> Unit,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(checked, onCheckedChange = onChange, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RoleBlockMinimumField(
    field: RoleMinimum,
    draft: RoleBlockDraft,
    enabled: Boolean,
    modifier: Modifier = Modifier.width(158.dp),
    onChange: (RoleBlockDraft) -> Unit,
) {
    OutlinedTextField(
        draft.minimums.getValue(field),
        { onChange(draft.copy(minimums = draft.minimums + (field to it))) },
        modifier = modifier,
        singleLine = true,
        enabled = enabled,
        label = { Text(field.label) },
        placeholder = { Text(field.placeholder) },
        isError = draft.isInvalid(field),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoleBlockList(
    detail: AccountRoleBlockDetail,
    evaluation: AccountRoleBlockingEvaluation,
    enabled: Boolean,
    onOverride: (String, AccountRoleManualOverride) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(RoleBlockFilter.ALL) }
    val reverification = detail.summary.reverificationRequired
    val matches = remember(query, filter, detail, evaluation) {
        val term = query.trim()
        evaluation.detailsByCharacterId.values.filter { role ->
            val hints = detail.evaluation.detailsByCharacterId[role.characterId]?.npcTemplateHints.orEmpty()
            val matchesFilter = when (filter) {
                RoleBlockFilter.ALL -> true
                RoleBlockFilter.BLOCKED -> !reverification && role.effectiveBlocked
                RoleBlockFilter.AUTO -> role.autoReasons.isNotEmpty()
                RoleBlockFilter.MANUAL -> role.manualOverride != AccountRoleManualOverride.FOLLOW_AUTO
                RoleBlockFilter.NPC -> role.owned == false || hints.isNotEmpty()
            }
            matchesFilter && (role.characterId.contains(term) ||
                role.catalogUnit?.unitId?.toString()?.contains(term) == true ||
                detail.characterNames[role.characterId]?.contains(term, ignoreCase = true) == true)
        }.sortedBy { it.characterId }
    }
    OutlinedTextField(
        query, { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("搜索角色名称或 ID") },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        RoleBlockFilter.entries.forEach { item ->
            FilterChip(selected = item == filter, onClick = { filter = item }, label = { Text(item.label) })
        }
    }
    if (matches.isEmpty()) {
        Text("没有匹配的角色", color = Muted, style = MaterialTheme.typography.bodySmall)
    } else {
        key(query.trim(), filter) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                items(matches, key = { it.characterId }) { role ->
                    RoleBlockRow(role, detail, enabled, onOverride)
                    HorizontalDivider(color = Line)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoleBlockRow(
    role: AccountRoleBlockingDetail,
    detail: AccountRoleBlockDetail,
    enabled: Boolean,
    onOverride: (String, AccountRoleManualOverride) -> Unit,
) {
    val id = role.characterId
    val name = detail.characterNames[id] ?: "角色 $id"
    val autoHit = role.autoReasons.isNotEmpty()
    val reverification = detail.summary.reverificationRequired
    val blocked = role.effectiveBlocked && !reverification
    val status = when {
        reverification -> "待重新验证"
        role.manualOverride == AccountRoleManualOverride.FORCE_ALLOW && autoHit -> "自动命中 · 已手动放行"
        role.manualOverride == AccountRoleManualOverride.FORCE_ALLOW -> "已手动放行"
        blocked -> "生效屏蔽"
        else -> "未屏蔽"
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            Text(id, Modifier.weight(1f), color = Muted, style = MaterialTheme.typography.bodySmall)
            StatusBadge(status, tone = if (blocked || reverification) StatusTone.WARN else StatusTone.NEUTRAL)
        }
        Text(role.investmentLabel(), color = Muted, style = MaterialTheme.typography.bodySmall)
        if (autoHit) {
            Text("自动命中：${role.autoReasons.joinToString("、") { it.label }}", style = MaterialTheme.typography.bodySmall)
        }
        val hints = detail.evaluation.detailsByCharacterId[id]?.npcTemplateHints.orEmpty()
        if (hints.isNotEmpty()) {
            val bundled = LabyrinthNpcCatalogLoader.loadBundled()
            val template = role.catalogUnit?.takeIf { detail.catalogSourceDbVersion == bundled.sourceDbVersion }
                ?.let(bundled::enhanceTemplateFor)
            Text("NPC 提示：${hints.joinToString("、") { it.label(template) }}", color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AccountRoleManualOverride.entries.forEach { option ->
                FilterChip(
                    selected = option == role.manualOverride,
                    enabled = enabled,
                    onClick = { onOverride(id, option) },
                    label = { Text(option.label) },
                )
            }
        }
    }
}

private fun AccountRoleBlockingDetail.investmentLabel(): String {
    val unit = investment ?: return if (owned == false) "未持有" else "未同步"
    return "Lv ${unit.level ?: "—"} · R ${unit.promotionLevel ?: "—"} · 星 ${unit.rarity ?: "—"}" +
        " · 专1 ${unit.uniqueEquip1Status.label(unit.uniqueEquip1Level)} · 专2 ${unit.uniqueEquip2Status.label(unit.uniqueEquip2Level)}"
}

private fun AccountUnitUniqueEquipStatus.label(level: Int?) = when (this) {
    AccountUnitUniqueEquipStatus.NOT_APPLICABLE -> "无"
    AccountUnitUniqueEquipStatus.LOCKED -> "未开"
    AccountUnitUniqueEquipStatus.EQUIPPED -> level?.let { "Lv$it" } ?: "已开"
    AccountUnitUniqueEquipStatus.UNKNOWN -> "未知"
}

private val AccountRoleManualOverride.label get() = when (this) {
    AccountRoleManualOverride.FOLLOW_AUTO -> "跟随自动"
    AccountRoleManualOverride.FORCE_BLOCK -> "手动屏蔽"
    AccountRoleManualOverride.FORCE_ALLOW -> "手动放行"
}

private val AccountRoleAutoBlockReason.label get() = when (this) {
    AccountRoleAutoBlockReason.UNOWNED_RENTAL -> "未持有（320 租借）"
    AccountRoleAutoBlockReason.LEVEL_BELOW_MIN -> "低于最低等级"
    AccountRoleAutoBlockReason.RANK_BELOW_MIN -> "低于最低 Rank"
    AccountRoleAutoBlockReason.RARITY_BELOW_MIN -> "低于最低星级"
    AccountRoleAutoBlockReason.MISSING_UNIQUE_EQUIP_1 -> "专武 1 未开"
    AccountRoleAutoBlockReason.UNIQUE_EQUIP_1_LEVEL_BELOW_MIN -> "专武 1 低于最低等级"
    AccountRoleAutoBlockReason.MISSING_UNIQUE_EQUIP_2 -> "专武 2 未开"
    AccountRoleAutoBlockReason.UNIQUE_EQUIP_2_LEVEL_BELOW_MIN -> "未达到专武 2 最低星级"
}

private fun AccountRoleNpcTemplateHint.label(template: LabyrinthNpcEnhanceTemplate?): String {
    fun withLevel(label: String, level: Int?) = if (level == null) label else "$label（NPC 模板 Lv$level）"
    return when (this) {
        AccountRoleNpcTemplateHint.LEVEL_BELOW_NPC_TEMPLATE -> "等级低于 NPC 模板"
        AccountRoleNpcTemplateHint.RANK_BELOW_NPC_TEMPLATE -> "Rank 低于 NPC 模板"
        AccountRoleNpcTemplateHint.RARITY_BELOW_NPC_TEMPLATE -> "星级低于 NPC 模板"
        AccountRoleNpcTemplateHint.MISSING_UNIQUE_EQUIP_1_VS_NPC_TEMPLATE -> withLevel("专武 1 未开", template?.uniqueEquipmentLevel1)
        AccountRoleNpcTemplateHint.UNIQUE_EQUIP_1_LEVEL_BELOW_NPC_TEMPLATE -> withLevel("专武 1 等级低于模板", template?.uniqueEquipmentLevel1)
        AccountRoleNpcTemplateHint.MISSING_UNIQUE_EQUIP_2_VS_NPC_TEMPLATE -> withLevel("专武 2 未开", template?.uniqueEquipmentLevel2)
        AccountRoleNpcTemplateHint.UNIQUE_EQUIP_2_LEVEL_BELOW_NPC_TEMPLATE -> withLevel("专武 2 等级低于模板", template?.uniqueEquipmentLevel2)
    }
}
