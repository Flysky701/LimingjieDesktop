package com.landosol.toolbox.desktop.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.landosol.toolbox.desktop.app.adapters.storage.*
import com.landosol.toolbox.desktop.app.control.ControlOps
import com.landosol.toolbox.desktop.app.control.ControlSessionUi
import com.landosol.toolbox.desktop.app.strategy.BattleModelHealth
import com.landosol.toolbox.desktop.app.ui.theme.DesktopCorners
import com.landosol.toolbox.desktop.app.ui.theme.LocalDesktopColors
import com.landosol.toolbox.labyrinth.*
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor

private enum class StrategySection(val label: String, val tooltip: String) {
    NN("NN 规则", "内置神经网络战斗选队（ONNX，覆盖普通 / EX / Boss 战）与官方结算分全局规划（Path B，局内差值 ≥ 200 分自动重规划），默认均已开启，是提分核心。"),
    REGULAR("普通规则", "传统评分权重与个人角色评分；在关闭 ONNX / Path B，或关卡不受支持、低置信与模型异常回退时兜底。"),
    GLOBAL("全局规则", "所有方案与 NN 共用的通用偏好：开局角色、Boss 编组、商店刷新、事件自定义、特装与响应速度。"),
}

@Composable
internal fun StrategiesPage(graph: ControlSessionUi) {
    val library by graph.labyrinthStrategySettings.library.collectAsState()
    val globalRules by graph.labyrinthStrategySettings.globalRules.collectAsState()
    val desktopSettings by graph.settings.state.collectAsState()
    val actions = rememberActions(graph)
    val navigation = LocalNavigationGuard.current
    var section by remember {
        mutableStateOf(
            if (desktopSettings.battleOnnxEnabled || desktopSettings.pathBPlanningEnabled) {
                StrategySection.NN
            } else {
                StrategySection.REGULAR
            },
        )
    }
    var editing by remember { mutableStateOf<StrategyProfile?>(null) }
    var editorDirty by remember { mutableStateOf(false) }
    var globalDirty by remember { mutableStateOf(false) }
    var ratings by remember { mutableStateOf<StrategyProfile?>(null) }
    var naming by remember { mutableStateOf<StrategyProfile?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<StrategyProfile?>(null) }
    var sharing by remember { mutableStateOf<StrategyProfile?>(null) }
    var importCode by remember { mutableStateOf<String?>(null) }
    ReportControlDirty("strategy", editorDirty || globalDirty || naming != null || creating)
    ratings?.let { profile -> RoleRatingsPage(graph, profile) { ratings = null }; return }
    editing?.let { profile ->
        DesktopStrategyEditor(
            graph = graph,
            profile = profile,
            saving = actions.working,
            message = actions.message,
            onDirtyChange = { editorDirty = it },
            onSave = { value ->
                actions.run {
                    editing = graph.labyrinthStrategySettings.edit(profile, value)
                    actions.message = "已保存，下次任务使用这套普通规则。"
                }
            },
            onOpenRatings = {
                editing = null
                ratings = profile
            },
            onClose = { editing = null },
        )
        return
    }

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column {
                Text("策略", style = MaterialTheme.typography.titleLarge)
                Text("所有设备共用 · 保存及切换后，下次任务生效", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                StrategySection.entries.forEach { tab ->
                    DesktopTooltip(tab.tooltip) {
                        FilterChip(
                            selected = section == tab,
                            onClick = {
                                if (section != tab) {
                                    navigation.request {
                                        actions.message = null
                                        section = tab
                                    }
                                }
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = Line)

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (section) {
                StrategySection.NN -> {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        BattleValueModelPanel(graph)
                        BattleModelStylePanel(graph)
                    }
                }

                StrategySection.REGULAR -> {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("普通规则", style = MaterialTheme.typography.titleMedium)
                                    Text("${library.profiles.size} 套", color = Muted, style = MaterialTheme.typography.bodySmall)
                                }
                                Text(
                                    "未启用 NN / Path B 时生效，或作为关卡不受支持、低置信与模型异常时的兜底规则；切换方案不影响「全局规则」。",
                                    color = Muted,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    actions.run {
                                        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
                                        check(clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) { "请先复制完整的配置分享码" }
                                        val code = clipboard.getData(DataFlavor.stringFlavor) as String
                                        if (code.trim().startsWith("LMJ1:")) {
                                            graph.labyrinthStrategySettings.importCode(code)
                                            actions.message = "已导入为新的普通规则方案，可编辑后启用；本机「全局规则」不受导入影响。"
                                        } else {
                                            LabyrinthConfigShareCodec.decode(code)
                                            importCode = code
                                        }
                                    }
                                },
                                shape = MaterialTheme.shapes.small,
                                enabled = !actions.working,
                            ) { Text("导入配置") }
                            Button(onClick = { creating = true }, shape = MaterialTheme.shapes.small, enabled = !actions.working) { Text("新建策略") }
                        }
                        Message(actions.message, onDismiss = { actions.message = null })
                        if (library.undoImport != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("可撤销最近一次配置导入（仅恢复普通规则与刷开局设置）", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Muted)
                                TextButton(
                                    onClick = {
                                        actions.run {
                                            graph.labyrinthStrategySettings.undoImport(library.revision)
                                            actions.message = "已恢复导入前的配置。"
                                        }
                                    },
                                    enabled = !actions.working,
                                ) { Text("撤销导入") }
                            }
                        }
                        library.profiles.sortedByDescending { it.id == library.activeId }.forEach { profile ->
                            key(profile.id) {
                                val active = profile.id == library.activeId
                                var menu by remember { mutableStateOf(false) }
                                Surface(
                                    shape = MaterialTheme.shapes.medium,
                                    border = BorderStroke(1.dp, if (active) Accent.copy(alpha = .5f) else Line),
                                    color = MaterialTheme.colorScheme.surface,
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Text(profile.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                            if (active) StatusBadge("当前启用", tone = StatusTone.OK, showDot = true)
                                            Text("修订 ${profile.revision}", style = MaterialTheme.typography.bodySmall, color = Muted)
                                            Box {
                                                TextButton(onClick = { menu = true }, enabled = !actions.working) { Text("更多 ⋯") }
                                                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                                                    DropdownMenuItem(text = { Text("名称与备注") }, onClick = { menu = false; naming = profile })
                                                    DropdownMenuItem(
                                                        text = { Text("创建副本") },
                                                        onClick = {
                                                            menu = false
                                                            actions.run {
                                                                graph.labyrinthStrategySettings.add("${profile.name.take(55)} 副本", profile.note, profile.settings)
                                                                actions.message = "副本已创建，可编辑后启用。"
                                                            }
                                                        },
                                                    )
                                                    DropdownMenuItem(text = { Text("分享配置") }, onClick = { menu = false; sharing = profile })
                                                    HorizontalDivider()
                                                    DropdownMenuItem(
                                                        text = { Text("删除", color = if (active) Muted else MaterialTheme.colorScheme.error) },
                                                        enabled = !active,
                                                        onClick = { menu = false; deleting = profile },
                                                    )
                                                }
                                            }
                                        }
                                        Text(strategySummary(profile.settings), color = Muted, style = MaterialTheme.typography.bodySmall)
                                        if (profile.note.isNotBlank()) {
                                            Text(profile.note, style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Button(onClick = { actions.message = null; editing = profile }, enabled = !actions.working, shape = MaterialTheme.shapes.small) {
                                                Text("编辑策略")
                                            }
                                            OutlinedButton(onClick = { ratings = profile }, enabled = !actions.working, shape = MaterialTheme.shapes.small) {
                                                Text("个人评分 · ${profile.settings.personalRoleScores.size}")
                                            }
                                            Spacer(Modifier.weight(1f))
                                            if (!active) {
                                                OutlinedButton(
                                                    onClick = {
                                                        actions.run {
                                                            graph.labyrinthStrategySettings.activate(profile.id)
                                                            actions.message = "已启用普通规则“${profile.name}”（本机「全局规则」保持不变）。"
                                                        }
                                                    },
                                                    enabled = !actions.working,
                                                    shape = MaterialTheme.shapes.small,
                                                ) { Text("启用此策略") }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                StrategySection.GLOBAL -> {
                    DesktopGlobalRulesEditor(
                        graph = graph,
                        saved = globalRules,
                        saving = actions.working,
                        message = actions.message,
                        onDismissMessage = { actions.message = null },
                        onDirtyChange = { globalDirty = it },
                        onSave = { value ->
                            actions.run {
                                graph.labyrinthStrategySettings.saveGlobalRules(value)
                                actions.message = "全局规则已保存，所有设备下次任务生效。"
                            }
                        },
                    )
                }
            }
        }
    }

    if (creating || naming != null) {
        val profile = naming
        var name by remember(profile?.id) { mutableStateOf(profile?.name.orEmpty()) }
        var note by remember(profile?.id) { mutableStateOf(profile?.note.orEmpty()) }
        if (LocalControlVisible.current) {
            AlertDialog(
                onDismissRequest = { if (!actions.working) { creating = false; naming = null } },
                title = { Text(if (profile == null) "新建普通规则方案" else "名称与备注") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(name, { if (it.length <= 60) name = it }, label = { Text("名称") }, singleLine = true)
                        OutlinedTextField(note, { if (it.length <= 300) note = it }, label = { Text("备注（可选）") }, maxLines = 3)
                        Message(actions.message)
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = name.isNotBlank() && !actions.working,
                        onClick = {
                            actions.run {
                                if (profile == null) {
                                    val id = graph.labyrinthStrategySettings.add(name, note)
                                    editing = graph.labyrinthStrategySettings.library.value.profiles.first { it.id == id }
                                } else {
                                    graph.labyrinthStrategySettings.edit(profile.copy(name = name, note = note))
                                }
                                creating = false
                                naming = null
                                actions.message = null
                            }
                        },
                    ) { Text(if (profile == null) "创建并编辑" else "保存") }
                },
                dismissButton = {
                    TextButton(enabled = !actions.working, onClick = { creating = false; naming = null }) { Text("取消") }
                },
            )
        }
    }
    deleting?.let { profile ->
        if (LocalControlVisible.current) {
            AlertDialog(
                onDismissRequest = { if (!actions.working) deleting = null },
                title = { Text("删除“${profile.name}”？") },
                text = {
                    Column {
                        Text("运行历史保留策略名称。删除前的策略库会保存在本地备份文件中。")
                        Message(actions.message)
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !actions.working,
                        onClick = {
                            actions.run {
                                graph.labyrinthStrategySettings.delete(profile.id)
                                deleting = null
                                actions.message = "策略已删除。"
                            }
                        },
                    ) { Text("删除") }
                },
                dismissButton = {
                    TextButton(enabled = !actions.working, onClick = { deleting = null }) { Text("取消") }
                },
            )
        }
    }
    if (LocalControlVisible.current && (sharing != null || importCode != null)) {
        ConfigurationShareDialog(
            graph, library, sharing ?: library.active, importCode,
            onImported = { msg -> actions.message = msg },
            onClose = { sharing = null; importCode = null },
        )
    }
}

private fun strategySummary(settings: LabyrinthStrategySettings): String = listOf(
    "玩家评分 ${settings.playerWeight}%",
    "前排：${settings.effectiveFrontlineSurvivalMode.label}",
    if (settings.attributePairingBonusEnabled) "属性增伤开" else "属性增伤关",
    if (settings.preferPureBossDamageSystem) "Boss 纯伤偏好" else "Boss 自由混编",
    "二/三队 ${settings.secondTeamWeight}%/${settings.thirdTeamWeight}%",
    "遗物目标 ${settings.baselineTarget} 层",
    "胜率估值 ${settings.normalWinRate}%/${settings.extremeWinRate}%",
).joinToString(" · ")

@Composable
private fun BattleModelStylePanel(graph: ControlSessionUi) {
    val saved by graph.settings.state.collectAsState()
    val actions = rememberActions(graph)
    val selectedStyle = LabyrinthBattleModelStyle.fromStoredName(saved.battleModelStyle)

    Surface(
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, Line),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("NN 战斗策略风格（三档）", style = MaterialTheme.typography.titleMedium)
                StatusBadge(selectedStyle.label, tone = if (saved.battleOnnxEnabled) StatusTone.INFO else StatusTone.NEUTRAL)
            }
            if (!saved.battleOnnxEnabled) {
                Text("当前未开启 ONNX 选队模型；下方档位已保存，开启后生效。", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            LabyrinthBattleModelStyle.entries.forEach { style ->
                val styleTooltip = when (style) {
                    LabyrinthBattleModelStyle.CONSERVATIVE ->
                        "几乎不牺牲胜率换速度，单队 Boss 预估胜率低于 80% 即降级多队；练度偏低或只想稳过时可选。"
                    LabyrinthBattleModelStyle.BALANCED ->
                        "默认推荐。高胜率前提下适度提速多赚 α 币，兼顾通关率与高分上限；单队 Boss 低于 70% 自动切多队兜底。"
                    LabyrinthBattleModelStyle.AGGRESSIVE ->
                        "更积极追求快打赚币以提高商店购买力，单队 Boss 低于 60% 才降级多队；冲榜可用，练度不足时风险略高。"
                }
                StrategyRadioCard(
                    label = style.label,
                    summary = style.summary,
                    detail = style.description,
                    selected = selectedStyle == style,
                    enabled = !actions.working,
                    tooltip = styleTooltip,
                ) {
                    actions.run {
                        graph.settings.update { it.copy(battleModelStyle = style.name) }
                        actions.message = "已切换 NN 策略风格：${style.label}（下局生效）。"
                    }
                }
            }
            HorizontalDivider(color = Line)
            Text(
                "启用 ONNX 后由内置 v3 模型决策普通 / EX / Boss 战（关卡不受支持或低置信时回退「普通规则」）；启用 Path B 后由规划负责角色、遗物、商店和事件估值（局内差值 ≥ 200 分自动重规划）。开局选人、Boss 编组与重试、商店开关与刷新起始区、事件自定义、特装及响应速度由「全局规则」控制。",
                style = MaterialTheme.typography.bodySmall,
                color = Muted,
            )
            Message(actions.message, onDismiss = { actions.message = null })
        }
    }
}

@Composable
private fun BattleValueModelPanel(graph: ControlSessionUi) {
    val saved by graph.settings.state.collectAsState()
    val battleModel by graph.battleModel.collectAsState()
    val modelActions = rememberActions(graph)
    val hostWindow = LocalDesktopWindow.current
    var bundlePath by remember(saved.battleOnnxBundlePath) { mutableStateOf(saved.battleOnnxBundlePath) }
    var directoryExpanded by remember {
        mutableStateOf(saved.battleOnnxBundlePath.isNotBlank() || battleModel.health == BattleModelHealth.FAILED)
    }
    LaunchedEffect(saved.battleOnnxBundlePath, battleModel.health) {
        if (saved.battleOnnxBundlePath.isNotBlank() || battleModel.health == BattleModelHealth.FAILED) {
            directoryExpanded = true
        }
    }
    fun saveBundlePath(path: String) {
        bundlePath = path
        modelActions.run { graph.settings.update { it.copy(battleOnnxBundlePath = path.trim()) } }
    }

    val badgeText = when (battleModel.health) {
        BattleModelHealth.DISABLED -> battleModel.health.label
        BattleModelHealth.READY, BattleModelHealth.LOADED ->
            listOfNotNull(battleModel.health.label, battleModel.bundleId?.takeIf(String::isNotBlank)).joinToString(" · ")
        BattleModelHealth.FAILED, BattleModelHealth.FALLBACK -> battleModel.health.label
    }
    val badgeTone = when (battleModel.health) {
        BattleModelHealth.READY, BattleModelHealth.LOADED -> StatusTone.OK
        BattleModelHealth.FALLBACK -> StatusTone.WARN
        BattleModelHealth.FAILED -> StatusTone.ERROR
        BattleModelHealth.DISABLED -> StatusTone.NEUTRAL
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, Line),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("迷宫战斗价值估计", style = MaterialTheme.typography.titleMedium)
                        StatusBadge(
                            badgeText,
                            tone = badgeTone,
                            showDot = battleModel.health == BattleModelHealth.READY || battleModel.health == BattleModelHealth.LOADED,
                        )
                    }
                    Text("NN 规则 · 开启 ONNX 或 Path B 时生效，更改开关或模型目录后下局生效", style = MaterialTheme.typography.bodySmall, color = Muted)
                }
                DesktopTooltip("重新校验模型文件完整性并重载本地 ONNX 战斗模型；一般仅在替换自定义模型后点击。") {
                    OutlinedButton(
                        onClick = { modelActions.run { modelActions.message = graph.messageRequest(ControlOps.BATTLE_MODEL_CHECK) } },
                        enabled = !modelActions.working,
                        shape = MaterialTheme.shapes.small,
                    ) { Text("校验并重载") }
                }
            }

            if (battleModel.health in setOf(BattleModelHealth.FAILED, BattleModelHealth.FALLBACK) && !battleModel.detail.isNullOrBlank()) {
                Message(
                    battleModel.detail,
                    tone = if (battleModel.health == BattleModelHealth.FAILED) StatusTone.ERROR else StatusTone.WARN,
                )
            } else if (battleModel.health == BattleModelHealth.DISABLED && !battleModel.detail.isNullOrBlank()) {
                Text(battleModel.detail!!, color = Muted, style = MaterialTheme.typography.bodySmall)
            }

            Surface(
                shape = DesktopCorners.sm,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, Line),
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
                    BattleEngineSwitchRow(
                        label = "使用本地 ONNX 战斗选队模型",
                        detail = "内置 v3 模型覆盖普通 / EX / Boss 战；关卡不受支持、低置信或关闭时回退「普通规则」",
                        checked = saved.battleOnnxEnabled,
                        enabled = !modelActions.working,
                        tooltip = "默认开启（推荐）。内置 v3 神经网络覆盖普通 / EX / Boss 战，挑选胜率高且剩时多的队伍（3 区 Boss 优先冲一刀拿 +2,300 金币）；关卡不受支持、低置信或模型异常时自动回退「普通规则」。",
                    ) { enabled ->
                        modelActions.run { graph.settings.update { it.copy(battleOnnxEnabled = enabled) } }
                    }
                    HorizontalDivider(color = Line)
                    BattleEngineSwitchRow(
                        label = "启用 Path B 全局收益规划",
                        detail = "统一规划商店买货/刷新、角色、遗物与事件，局内路线收益差 ≥ 200 分自动重规划；关闭后商店沿用原固定规则。",
                        checked = saved.pathBPlanningEnabled,
                        enabled = !modelActions.working,
                        tooltip = "默认开启（推荐）。按官方结算分精确规划 3–5 区商店买货、刷新与留币，统一估值角色、遗物与事件，并在局内出现 ≥ 200 分更优路径时自动重规划。",
                    ) { enabled ->
                        modelActions.run { graph.settings.update { it.copy(pathBPlanningEnabled = enabled) } }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("生效目录 · ${battleModel.source.label}", style = MaterialTheme.typography.labelSmall, color = Muted)
                    SelectionContainer {
                        Text(
                            battleModel.resolvedPath.ifBlank { "未解析" },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                DesktopTooltip("安装包已内置默认战斗模型，新手无需设置；仅在需要试用其他模型包时展开填写目录。") {
                    TextButton(
                        onClick = { directoryExpanded = !directoryExpanded },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text(if (directoryExpanded) "收起目录设置" else "自定义目录", style = MaterialTheme.typography.bodySmall) }
                }
            }

            if (battleModel.overriddenByEnv) {
                Text(
                    "当前路径由环境变量或 JVM 参数覆盖，下方自定义目录暂不生效。",
                    color = LocalDesktopColors.current.warn,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            if (directoryExpanded) {
                OutlinedTextField(
                    value = bundlePath,
                    onValueChange = { bundlePath = it },
                    label = { Text("本地模型目录") },
                    placeholder = { Text("留空则使用默认数据目录") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !modelActions.working,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            modelActions.run {
                                val selectedDir = chooseDirectory("选择本地模型目录", bundlePath, hostWindow) ?: return@run
                                bundlePath = selectedDir.absolutePath
                                graph.settings.update { it.copy(battleOnnxBundlePath = selectedDir.absolutePath.trim()) }
                            }
                        },
                        enabled = !modelActions.working,
                        shape = MaterialTheme.shapes.small,
                    ) { Text("选择目录") }
                    Button(
                        onClick = { saveBundlePath(bundlePath.trim()) },
                        enabled = !modelActions.working && bundlePath.trim() != saved.battleOnnxBundlePath,
                        shape = MaterialTheme.shapes.small,
                    ) { Text("保存目录") }
                    TextButton(
                        onClick = { saveBundlePath("") },
                        enabled = !modelActions.working && (bundlePath.isNotEmpty() || saved.battleOnnxBundlePath.isNotEmpty()),
                        shape = MaterialTheme.shapes.small,
                    ) { Text("恢复默认") }
                }
            }

            Message(modelActions.message, onDismiss = { modelActions.message = null })
        }
    }
}

@Composable
private fun BattleEngineSwitchRow(
    label: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean,
    tooltip: String? = null,
    onChange: (Boolean) -> Unit,
) {
    DesktopTooltip(tooltip, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                DesktopTooltipLabel(
                    text = label,
                    tooltip = tooltip,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) LocalContentColor.current else Muted,
                )
                Text(detail, style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
    }
}
