package com.landosol.toolbox.desktop.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.landosol.toolbox.AppVersion
import com.landosol.toolbox.desktop.app.control.ControlSessionUi
import com.landosol.toolbox.desktop.app.ui.theme.DesktopCorners
import com.landosol.toolbox.desktop.app.update.AppReleaseFeedParser
import com.landosol.toolbox.desktop.app.update.AppReleaseInfo
import com.landosol.toolbox.desktop.app.update.AppUpdateChecker
import com.landosol.toolbox.desktop.app.update.AppUpdateStatus
import com.landosol.toolbox.desktop.app.update.UpdateProvider
import com.landosol.toolbox.desktop.platform.BrowserLauncher
import com.landosol.toolbox.desktop.platform.UpdateSource

@Composable
internal fun AppUpdateTopBarBadge(
    release: AppReleaseInfo,
    onClick: () -> Unit,
) {
    val fg = toneForegroundColor(StatusTone.INFO)
    val bg = toneContainerColor(StatusTone.INFO)
    val label = if (release.prerelease) "发现测试版 ${release.version}" else "发现新版本 ${release.version}"
    DesktopTooltip("点击查看 ${release.version} 更新说明与下载入口（来源：${release.provider.label}）") {
        Surface(
            onClick = onClick,
            color = bg,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, fg.copy(alpha = 0.36f)),
        ) {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(Modifier.size(6.dp), shape = CircleShape, color = fg) {}
                Text(
                    label,
                    color = fg,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun AppUpdateDialog(
    currentVersion: String,
    release: AppReleaseInfo,
    isIgnored: Boolean,
    onDismiss: () -> Unit,
    onSnooze: (() -> Unit)?,
    onIgnore: () -> Unit,
) {
    var browserNotice by remember(release.htmlUrl) { mutableStateOf<String?>(null) }
    var failedUrl by remember(release.htmlUrl) { mutableStateOf<String?>(null) }
    val githubFallbackUrl = remember(release.tagName) {
        AppReleaseFeedParser.defaultReleaseUrl(UpdateProvider.GITHUB, AppUpdateChecker.DEFAULT_GITHUB_REPO, release.tagName)
    }
    fun openUrl(url: String) {
        val opened = runCatching { BrowserLauncher.open(url) }.getOrDefault(false)
        if (opened) {
            failedUrl = null
            browserNotice = "已在浏览器中打开发布页"
        } else {
            failedUrl = url
            browserNotice = null
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.widthIn(min = 440.dp, max = 560.dp).fillMaxWidth(),
            shape = DesktopCorners.lg,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, Line),
            tonalElevation = 4.dp,
        ) {
            Column(
                Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "发现新版本 ${release.version}",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    StatusBadge(
                        if (release.fromTagFallback) "来源：${release.provider.label} 标签" else "来源：${release.provider.label}",
                        tone = StatusTone.INFO,
                    )
                    if (release.prerelease) {
                        StatusBadge("测试版", tone = StatusTone.WARN)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "当前版本：$currentVersion → 最新版本：${release.version}（${release.tagName}）",
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                    val publishedDate = release.publishedAt.take(10).takeIf { it.length == 10 }
                    val subtitle = listOfNotNull(
                        release.title.takeIf { it.isNotBlank() && it != release.tagName && it != release.version },
                        publishedDate?.let { "发布日期：$it" },
                    ).joinToString(" · ")
                    if (subtitle.isNotEmpty()) {
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp, max = 260.dp),
                    shape = DesktopCorners.sm,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, Line),
                ) {
                    SelectionContainer {
                        Text(
                            text = release.notes.ifBlank { "该发行版未提供文字说明，请前往发布页查看详情。" },
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = DesktopCorners.sm,
                    color = toneContainerColor(StatusTone.WARN),
                    border = BorderStroke(1.dp, toneForegroundColor(StatusTone.WARN).copy(alpha = 0.28f)),
                ) {
                    Text(
                        "便携包更新提示：更新前请先退出助手并备份，仅替换程序文件，保留 data 与 -run-tabs 目录。",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                failedUrl?.let { manualUrl ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = DesktopCorners.sm,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, Line),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("未能自动打开系统浏览器，请手动复制下方发布页链接：", style = MaterialTheme.typography.bodySmall, color = Muted)
                            SelectionContainer {
                                Text(manualUrl, style = MaterialTheme.typography.bodySmall, color = Accent)
                            }
                            OutlinedButton(
                                shape = MaterialTheme.shapes.small,
                                onClick = {
                                    copyText(manualUrl)
                                    browserNotice = "已复制发布页链接"
                                },
                            ) { Text("复制链接") }
                        }
                    }
                }

                Message(
                    text = browserNotice,
                    onDismiss = { browserNotice = null },
                    tone = if (failedUrl != null) StatusTone.WARN else StatusTone.OK,
                )

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!isIgnored) {
                        TextButton(onClick = onIgnore) { Text("忽略此版本") }
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { onSnooze?.invoke() ?: onDismiss() }) {
                        Text(if (onSnooze != null) "稍后提醒" else "关闭")
                    }
                    if (release.fromTagFallback && release.provider == UpdateProvider.GITEE) {
                        OutlinedButton(
                            shape = MaterialTheme.shapes.small,
                            onClick = { openUrl(release.htmlUrl) },
                        ) { Text("打开 Gitee ↗") }
                        Button(
                            shape = MaterialTheme.shapes.small,
                            onClick = { openUrl(githubFallbackUrl) },
                        ) { Text("前往 GitHub 下载 ↗") }
                    } else {
                        Button(
                            shape = MaterialTheme.shapes.small,
                            onClick = { openUrl(release.htmlUrl) },
                        ) { Text("前往 ${release.provider.label} 下载 ↗") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppUpdateSettingsPanel(
    graph: ControlSessionUi,
    onOpenUpdateDetail: (() -> Unit)? = null,
) {
    val settings by graph.settings.state.collectAsState()
    val appUpdate by graph.appUpdate.collectAsState()
    val actions = rememberActions(graph)
    var localDialogRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
    val checking = appUpdate.status == AppUpdateStatus.CHECKING
    val release = appUpdate.release

    Panel("应用更新") {
        Detail("当前版本", AppVersion.label)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("更新状态", Modifier.width(125.dp), color = Muted, style = MaterialTheme.typography.bodySmall)
            val (badgeText, badgeTone, showDot) = when (appUpdate.status) {
                AppUpdateStatus.IDLE -> Triple("尚未检查", StatusTone.NEUTRAL, false)
                AppUpdateStatus.CHECKING -> Triple("正在检查…", StatusTone.INFO, true)
                AppUpdateStatus.UP_TO_DATE -> Triple("已是最新版本", StatusTone.OK, false)
                AppUpdateStatus.UPDATE_AVAILABLE -> Triple(
                    "发现新版本 ${release?.version.orEmpty()}".trim(),
                    StatusTone.INFO,
                    true,
                )
                AppUpdateStatus.FAILED -> Triple("检查失败", StatusTone.ERROR, false)
            }
            StatusBadge(badgeText, tone = badgeTone, showDot = showDot)
            if (appUpdate.status == AppUpdateStatus.UPDATE_AVAILABLE &&
                release != null &&
                settings.ignoredUpdateVersion == release.version
            ) {
                Text("已忽略顶栏提醒", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        }

        if (checking) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        if (appUpdate.status != AppUpdateStatus.IDLE && appUpdate.status != AppUpdateStatus.CHECKING && !appUpdate.message.isNullOrBlank()) {
            val tone = when (appUpdate.status) {
                AppUpdateStatus.UP_TO_DATE -> StatusTone.OK
                AppUpdateStatus.UPDATE_AVAILABLE -> StatusTone.INFO
                AppUpdateStatus.FAILED -> StatusTone.ERROR
                else -> StatusTone.INFO
            }
            Message(appUpdate.message, tone = tone)
        }
        Message(actions.message, onDismiss = { actions.message = null })

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                shape = MaterialTheme.shapes.small,
                enabled = !actions.working && !checking,
                onClick = { actions.run { graph.checkAppUpdate() } },
            ) { Text(if (checking) "正在检查…" else "检查更新") }

            if (appUpdate.status == AppUpdateStatus.UPDATE_AVAILABLE && release != null) {
                Button(
                    shape = MaterialTheme.shapes.small,
                    onClick = {
                        if (onOpenUpdateDetail != null) onOpenUpdateDetail()
                        else localDialogRelease = release
                    },
                ) { Text("查看新版本 ${release.version}") }
            }

            if (settings.ignoredUpdateVersion.isNotBlank()) {
                TextButton(
                    enabled = !actions.working,
                    onClick = {
                        actions.run { graph.settings.update { it.copy(ignoredUpdateVersion = "") } }
                    },
                ) { Text("恢复已忽略版本（${settings.ignoredUpdateVersion}）") }
            }
        }

        HorizontalDivider(color = Line)

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("更新源", style = MaterialTheme.typography.labelLarge)
            UpdateSource.entries.forEach { source ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = settings.updateSource == source,
                            enabled = !actions.working,
                            role = Role.RadioButton,
                            onClick = { actions.run { graph.settings.update { it.copy(updateSource = source) } } },
                        )
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = settings.updateSource == source,
                        onClick = null,
                        enabled = !actions.working,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(source.label, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(
                    value = settings.autoCheckUpdates,
                    enabled = !actions.working,
                    role = Role.Checkbox,
                    onValueChange = { checked ->
                        actions.run { graph.settings.update { it.copy(autoCheckUpdates = checked) } }
                    },
                )
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(settings.autoCheckUpdates, onCheckedChange = null, enabled = !actions.working)
            Spacer(Modifier.width(6.dp))
            Text("启动时自动检查更新", style = MaterialTheme.typography.bodyMedium)
        }

        val prereleaseTip = "默认仅提示正式版更新；开启后同时检查并提示 beta 等测试版发行。"
        DesktopTooltip(prereleaseTip, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = settings.includePrereleaseUpdates,
                        enabled = !actions.working,
                        role = Role.Checkbox,
                        onValueChange = { checked ->
                            actions.run { graph.settings.update { it.copy(includePrereleaseUpdates = checked) } }
                        },
                    )
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(settings.includePrereleaseUpdates, onCheckedChange = null, enabled = !actions.working)
                Spacer(Modifier.width(6.dp))
                DesktopTooltipLabel("接收测试版（Beta）更新提示", prereleaseTip)
            }
        }

        Text(
            "更新检查遵循「网络与窗口」中的代理模式；启动自动检查失败时仅记录日志，不会打断当前操作。",
            color = Muted,
            style = MaterialTheme.typography.bodySmall,
        )
    }

    localDialogRelease?.let { shown ->
        AppUpdateDialog(
            currentVersion = appUpdate.currentVersion,
            release = shown,
            isIgnored = settings.ignoredUpdateVersion == shown.version,
            onDismiss = { localDialogRelease = null },
            onSnooze = null,
            onIgnore = {
                localDialogRelease = null
                actions.run { graph.settings.update { it.copy(ignoredUpdateVersion = shown.version) } }
            },
        )
    }
}
