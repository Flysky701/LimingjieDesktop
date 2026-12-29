package com.landosol.toolbox.desktop.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.landosol.toolbox.desktop.app.control.ControlSessionUi
import com.landosol.toolbox.desktop.app.ui.theme.DesktopCorners
import com.landosol.toolbox.desktop.app.ui.theme.LocalDesktopColors
import com.landosol.toolbox.labyrinth.*

private enum class GlobalRuleGroup(val label: String, val icon: String) {
    OPENING("开局角色优先级", "person"),
    COMBAT("战斗通用流程", "play_arrow"),
    SHOP("商店购买与刷新", "bar_chart"),
    EVENTS("事件自定义分支", "search"),
    EQUIPMENT("特别装备自动穿戴", "tune"),
    PERFORMANCE("识别响应速度", "settings"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DesktopGlobalRulesEditor(
    graph: ControlSessionUi,
    saved: LabyrinthGlobalRules,
    saving: Boolean,
    message: String?,
    onDismissMessage: () -> Unit,
    onDirtyChange: (Boolean) -> Unit,
    onSave: (LabyrinthGlobalRules) -> Unit,
) {
    var draft by remember(saved) { mutableStateOf(saved) }
    var group by remember { mutableStateOf(GlobalRuleGroup.OPENING) }
    var editingOpeningRoster by remember { mutableStateOf(false) }
    var previewAccountId by remember { mutableStateOf<Long?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var pendingExit by remember { mutableStateOf<(() -> Unit)?>(null) }

    val dirty = draft != saved
    SideEffect { onDirtyChange(dirty) }
    DisposableEffect(Unit) { onDispose { onDirtyChange(false) } }

    val navigation = LocalNavigationGuard.current
    val requestExit: (() -> Unit) -> Unit = { action ->
        if (saving) Unit
        else if (dirty) pendingExit = action
        else action()
    }
    SideEffect { navigation.intercept = { next -> requestExit(next) } }
    DisposableEffect(navigation) { onDispose { navigation.intercept = null } }

    if (editingOpeningRoster) {
        DesktopOpeningRosterEditor(
            graph = graph,
            rosters = draft.openingRosters,
            onChange = { guildId, slots ->
                draft = draft.copy(
                    openingRosters = if (slots == null) draft.openingRosters - guildId else draft.openingRosters + (guildId to slots),
                )
            },
            onClose = { editingOpeningRoster = false },
            backLabel = "返回全局规则",
            previewAccountId = previewAccountId,
            onPreviewAccountChange = { previewAccountId = it },
        )
    } else {
        Column(Modifier.fillMaxSize()) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("全局规则", style = MaterialTheme.typography.titleMedium)
                            StatusBadge("所有方案与 NN 共用", tone = StatusTone.INFO)
                            if (dirty) StatusBadge("未保存", tone = StatusTone.WARN)
                        }
                        Text("独立存储，切换「普通规则」方案或导入分享码都不会覆盖此处配置 · 保存后从下次任务生效", style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                    TextButton(onClick = { confirmReset = true }, enabled = !saving) { Text("恢复默认") }
                }
            }
            HorizontalDivider(color = Line)

            Row(Modifier.weight(1f).fillMaxWidth()) {
                Surface(Modifier.width(184.dp).fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("全局规则分类", Modifier.padding(horizontal = 8.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium, color = Muted)
                        GlobalRuleGroup.entries.forEach { item ->
                            val active = group == item
                            Surface(
                                onClick = { group = item },
                                shape = DesktopCorners.sm,
                                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Symbol(item.icon, tint = if (active) Accent else Muted, modifier = Modifier.size(17.dp))
                                    Text(item.label, style = MaterialTheme.typography.bodySmall, color = if (active) Accent else LocalContentColor.current)
                                }
                            }
                        }
                    }
                }
                VerticalDivider(color = Line)

                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Message(message, onDismiss = onDismissMessage)
                    when (group) {
                        GlobalRuleGroup.OPENING -> {
                            Panel("开局角色优先级") {
                                Text(desktopOpeningRosterSummary(draft.openingRosters), style = MaterialTheme.typography.bodyMedium)
                                Text("为每个公会自定义 3 个槽位的候选角色顺序；所有「普通规则」方案与 NN / Path B 共用，公会附赠角色由游戏决定。", style = MaterialTheme.typography.bodySmall, color = Muted)
                                draft.openingRosterError()?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                                OpeningRosterConflictPreview(graph, draft.openingRosters, previewAccountId, { previewAccountId = it })
                                DesktopTooltip("查看或修改各公会开局 3 槽候选角色顺序。已内置 10 公会常用高分阵容，新手无需修改。") {
                                    OutlinedButton(onClick = { editingOpeningRoster = true }, enabled = !saving, shape = MaterialTheme.shapes.small) {
                                        Text("编辑开局角色")
                                    }
                                }
                            }
                        }

                        GlobalRuleGroup.COMBAT -> {
                            Panel("Boss 编组与失败重试") {
                                StrategyRadioCard(
                                    label = "Boss 单队编组（默认）",
                                    summary = "只配置第一队 · 3 区一刀 +2,300 金币",
                                    detail = "确认第二、三队为空后开战，配合下方失败切多队兜底（默认 0 次重试，首败即切多队）。",
                                    selected = draft.bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM,
                                    enabled = !saving,
                                    tooltip = "默认推荐。只上第一队冲一刀，3 区 Boss 一刀通关可多拿 +2,300 金币；配合下方默认 0 次重试，首次单队失败即立即切多队兜底，兼顾高分与通关率。",
                                ) { draft = draft.copy(bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM) }
                                StrategyRadioCard(
                                    label = "Boss 多队编组",
                                    summary = "最多自动配置三支互不重复队伍",
                                    detail = "按当前角色池自动组成 3/2/1 队并优化总评分，跳过单队尝试。",
                                    selected = draft.bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM,
                                    enabled = !saving,
                                    tooltip = "直接最多编 3 队稳推，不尝试单队一刀；最省心但 3 区 Boss 无法触发一刀 +2,300 金币奖励。",
                                ) { draft = draft.copy(bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM) }
                                HorizontalDivider(color = Line)
                                StrategySwitchRow(
                                    label = "单队 Boss 失败后切换多队",
                                    detail = "仅单队模式生效。达到重试次数仍失败时切多队（开启生存门槛时 1 号位放宽到 40 分）；开启 NN 时按 NN 策略风格阈值提前切换。",
                                    checked = draft.singleBossFallbackToMultiAfterThreeFailures,
                                    enabled = !saving,
                                    tooltip = "仅单队 Boss 模式生效。单队连败达到重试上限后自动改用多队通关，防止卡死（推荐开启）。",
                                ) { draft = draft.copy(singleBossFallbackToMultiAfterThreeFailures = it) }
                                StrategySliderRow(
                                    label = "单队 Boss 重新挑战次数",
                                    value = draft.singleBossRetryCountBeforeMulti,
                                    range = 0..10,
                                    suffix = "次",
                                    enabled = !saving && draft.singleBossFallbackToMultiAfterThreeFailures,
                                    tooltip = "仅单队 Boss 模式生效。默认 0 次：首次单队失败后不重复重试，立即切换多队兜底（既保留 3 区 Boss 一刀 +2,300 金币机会又不卡关）；调大后会在切多队前允许单队重打对应次数。",
                                ) { draft = draft.copy(singleBossRetryCountBeforeMulti = it) }
                            }
                            Panel("普通战与战败处理") {
                                StrategySwitchRow(
                                    label = "普战跳编队",
                                    detail = "仅普通战首次尝试沿用已确认的满 5 人队伍，跳过重新选人；关闭按推荐阵容编组。",
                                    checked = draft.normalBattleSkipTeamSelectionEnabled,
                                    enabled = !saving,
                                    tooltip = "开启后普通战直接沿用上次满 5 人队伍以节省点击时间；关闭时每次按最新角色池重编更稳（默认关闭）。",
                                ) { draft = draft.copy(normalBattleSkipTeamSelectionEnabled = it) }
                                HorizontalDivider(color = Line)
                                StrategySwitchRow(
                                    label = "3 次失败后自动重刷开局",
                                    detail = "首次挑战 + 2 次重挑战均失败后停止视觉执行，调用刷开局撤退并重刷。",
                                    checked = draft.rerollAfterThreeBattleFailures,
                                    enabled = !saving,
                                    tooltip = "同一战斗连败 3 次通常说明当前局练度或遗物不足，自动撤退并刷下一局，避免挂机卡死（推荐开启）。",
                                ) { draft = draft.copy(rerollAfterThreeBattleFailures = it) }
                            }
                        }

                        GlobalRuleGroup.SHOP -> {
                            Message("此处的商店开关与刷新起始区域同时作用于「普通规则」与 Path B 全局规划，两套引擎均严格遵守。", tone = StatusTone.INFO)
                            Panel("商店购买与刷新") {
                                StrategySwitchRow(
                                    label = "商店购买与刷新（总开关）",
                                    detail = "关闭后进入商店直接退出，不购买也不刷新。",
                                    checked = draft.buyRelics,
                                    enabled = !saving,
                                    tooltip = "商店总开关。关闭后不花 α 币买遗物或印记，会大幅降低结算分，务必保持开启。",
                                ) { draft = draft.copy(buyRelics = it) }
                                StrategySwitchRow(
                                    label = "允许商店刷新",
                                    detail = "买完当前可确认遗物后，才花费金币刷新商店。",
                                    checked = draft.refreshShop,
                                    enabled = !saving && draft.buyRelics,
                                    tooltip = "开启后在合适时机花费 300 / 600 金币刷新货架，把剩余金币充分转化为遗物与印记分数（推荐开启）。",
                                ) { draft = draft.copy(refreshShop = it) }
                                if (draft.buyRelics && draft.refreshShop) {
                                    StrategySliderRow(
                                        label = "允许刷新起始区域",
                                        value = draft.refreshFromArea,
                                        range = 1..5,
                                        suffix = "区",
                                        enabled = !saving,
                                        tooltip = "允许商店执行刷新的最早区域（默认 3 区）。开启 Path B 时会统筹后续商店预算且 3 区至多刷新 1 次，仅在确认能提分时刷新；若关闭 Path B 想保底留币给 5 区，可调回 5 区。",
                                    ) { draft = draft.copy(refreshFromArea = it) }
                                    if (draft.refreshFromArea < 3) {
                                        Text("注意：1–2 区刷新性价比偏低，提前刷新会消耗后续商店金币。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    } else if (draft.refreshFromArea < 5) {
                                        Text("开启 Path B 时会结合后续商店预算自动决定是否提前刷新（3 区至多 1 次）；若关闭 Path B 想保底留币到 5 区，可调为 5 区。", color = Muted, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }

                        GlobalRuleGroup.EVENTS -> {
                            Panel("事件自定义分支") {
                                StrategySwitchRow(
                                    label = "启用事件自定义",
                                    detail = "同时作用于「普通规则」与 Path B；开启后优先点击指定分支，按钮不可用时自动回退默认决策，不硬点。",
                                    checked = draft.eventCustomizationEnabled,
                                    enabled = !saving,
                                    tooltip = "默认关闭：由 Path B / 收益模型根据当前金币与阵容动态挑选期望得分最高的分支。仅在想按固定习惯手选时开启。",
                                ) { draft = draft.copy(eventCustomizationEnabled = it) }
                                val configured = draft.configuredEventChoiceOverrides()
                                LabyrinthCustomEventCatalog.cards.forEach { card ->
                                    val selectedChoice = card.choices.firstOrNull { it.runtimeName == configured[card.runtimeName] }
                                    Surface(
                                        Modifier.fillMaxWidth(),
                                        shape = DesktopCorners.sm,
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        border = BorderStroke(1.dp, Line),
                                    ) {
                                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(card.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                                if (card.id == "arena") StatusBadge("四区共用", tone = StatusTone.INFO)
                                            }
                                            card.choices.sortedBy { it.slot }.forEach { choice ->
                                                val chosen = selectedChoice == choice
                                                val activeEnabled = !saving && draft.eventCustomizationEnabled
                                                Row(
                                                    Modifier.fillMaxWidth()
                                                        .selectable(selected = chosen, enabled = activeEnabled, role = Role.RadioButton) {
                                                            draft = draft.copy(
                                                                eventChoiceOverrides = draft.eventChoiceOverrides + (card.runtimeName to choice.runtimeName),
                                                            )
                                                        }
                                                        .padding(vertical = 3.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    RadioButton(selected = chosen, onClick = null, enabled = activeEnabled, modifier = Modifier.size(22.dp))
                                                    Column(Modifier.weight(1f)) {
                                                        Text(choice.name, style = MaterialTheme.typography.bodySmall, color = if (activeEnabled) LocalContentColor.current else Muted)
                                                        Text(choice.description, style = MaterialTheme.typography.labelSmall, color = Muted)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        GlobalRuleGroup.EQUIPMENT -> {
                            Panel("特别装备自动穿戴") {
                                Text("仅在队伍编组页尝试点击「特别装备设定 → 自动穿戴」，并按勾选关卡类型生效。", style = MaterialTheme.typography.bodySmall, color = Muted)
                                StrategyRadioCard(
                                    label = "关闭（默认）",
                                    summary = "0 次额外点击",
                                    detail = "编组页不触碰特别装备。",
                                    selected = draft.specialEquipmentMode == LabyrinthSpecialEquipmentMode.OFF,
                                    enabled = !saving,
                                    tooltip = "默认推荐。不操作特别装备，省去多余界面点击，整局流程最快最稳。",
                                ) { draft = draft.copy(specialEquipmentMode = LabyrinthSpecialEquipmentMode.OFF) }
                                StrategyRadioCard(
                                    label = "自动穿戴",
                                    summary = "按关卡类型触发（默认 EX / BOSS）",
                                    detail = "进入所选关卡类型的编组页时自动穿戴，默认跳过普通战以减少多余点击。",
                                    selected = draft.specialEquipmentMode == LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
                                    enabled = !saving,
                                    tooltip = "进入所选关卡编组页时自动点击穿戴特别装备（默认仅勾选 EX / BOSS 战），可略增战力与胜率，但会增加对应战斗的界面操作耗时。",
                                ) { draft = draft.copy(specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP) }
                                if (draft.specialEquipmentMode == LabyrinthSpecialEquipmentMode.AUTO_EQUIP) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        LabyrinthCombatKind.entries.forEach { kind ->
                                            val label = when (kind) {
                                                LabyrinthCombatKind.NORMAL -> "普通战"
                                                LabyrinthCombatKind.EX -> "EX 战"
                                                LabyrinthCombatKind.BOSS -> "BOSS 战"
                                            }
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Checkbox(
                                                    checked = draft.autoEquipsSpecialEquipment(kind),
                                                    onCheckedChange = { checked ->
                                                        draft = draft.copy(
                                                            specialEquipmentKinds = if (checked) draft.specialEquipmentKinds + kind else draft.specialEquipmentKinds - kind,
                                                        )
                                                    },
                                                    enabled = !saving,
                                                )
                                                Text(label, style = MaterialTheme.typography.bodySmall)
                                            }
                                        }
                                    }
                                    if (draft.specialEquipmentKinds.isEmpty()) {
                                        Text(LabyrinthStrategySettings.SPECIAL_EQUIPMENT_EMPTY_KINDS_ERROR, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }

                        GlobalRuleGroup.PERFORMANCE -> {
                            Panel("识别响应速度") {
                                DesktopTooltipLabel(
                                    text = "快速档按截图通道自适应 100 / 250 / 350 ms 采集，高速截图时以 100 ms 节拍识别；标准省电档限频至 500 ms 识别以降低 CPU 占用。",
                                    tooltip = "快速档（300 ms 档位）在高速截图通道下自动启用 100 ms 细节识别节拍；标准省电档将细节识别限频到 500 ms，更省 CPU。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Muted,
                                    wrapWithTooltip = true,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    DesktopTooltip("默认推荐。按截图通道自适应 100 / 250 / 350 ms 采集，高速截图时以 100 ms 节拍快速识别，点击更跟手、整局耗时更短。") {
                                        FilterChip(
                                            selected = draft.responseIntervalMillis == RESPONSE_INTERVAL_FAST,
                                            onClick = { draft = draft.copy(responseIntervalMillis = RESPONSE_INTERVAL_FAST) },
                                            label = { Text("${RESPONSE_INTERVAL_FAST} ms · 快速（默认）") },
                                            enabled = !saving,
                                        )
                                    }
                                    DesktopTooltip("将识别节拍限频至 500 ms 的低 CPU 模式，适合多开模拟器或低配电脑以减轻系统负载。") {
                                        FilterChip(
                                            selected = draft.responseIntervalMillis == RESPONSE_INTERVAL_STANDARD,
                                            onClick = { draft = draft.copy(responseIntervalMillis = RESPONSE_INTERVAL_STANDARD) },
                                            label = { Text("${RESPONSE_INTERVAL_STANDARD} ms · 标准省电") },
                                            enabled = !saving,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = Line)
            val validationError = draft.validationError()
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        validationError ?: if (saving) "正在保存…" else if (dirty) "有未保存的全局规则修改" else "全局规则已保存 · 下次任务生效",
                        Modifier.weight(1f),
                        color = if (validationError != null) MaterialTheme.colorScheme.error else if (dirty) LocalDesktopColors.current.warn else Muted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = { draft = saved },
                        enabled = !saving && dirty,
                        shape = MaterialTheme.shapes.small,
                    ) { Text("撤销修改") }
                    Button(
                        onClick = { onSave(draft) },
                        enabled = draft.canSaveDraft(saved, saving),
                        shape = MaterialTheme.shapes.small,
                    ) { Text(if (saving) "保存中…" else "保存全局规则") }
                }
            }
        }
    }

    if (confirmReset && LocalControlVisible.current) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("恢复全部默认全局规则？") },
            text = {
                Text("将所有全局规则字段恢复为默认值，包括已自定义的开局角色优先级（${draft.openingRosters.size} 个公会）与事件自定义分支覆盖；需点击「保存全局规则」才会生效。")
            },
            confirmButton = { TextButton(onClick = { draft = LabyrinthGlobalRules(); confirmReset = false }) { Text("恢复默认") } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
        )
    }

    pendingExit?.takeIf { LocalControlVisible.current }?.let { next ->
        AlertDialog(
            onDismissRequest = { pendingExit = null },
            title = { Text("放弃未保存的全局规则修改？") },
            text = { Text("全局规则草稿尚未保存，离开将丢弃这些修改。") },
            confirmButton = {
                TextButton(onClick = {
                    val action = next
                    pendingExit = null
                    draft = saved
                    action()
                }) { Text("放弃修改") }
            },
            dismissButton = { TextButton(onClick = { pendingExit = null }) { Text("继续编辑") } },
        )
    }
}
