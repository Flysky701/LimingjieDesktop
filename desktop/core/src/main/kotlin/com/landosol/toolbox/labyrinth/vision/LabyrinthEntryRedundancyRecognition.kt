package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.logging.LogRedactor
import com.landosol.toolbox.desktop.shared.OcrRecognizedBox
import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
enum class LabyrinthEntryRedundancyKind {
    /** 数据/资源下载确认弹窗（优先选无语音，否则确认/下载）。 */
    DOWNLOAD_PROMPT,

    /** 数据/资源下载进度画面（等待推进，不点击，并放宽入口总超时）。 */
    DOWNLOAD_IN_PROGRESS,

    /** 下载失败/网络异常重试弹窗（不含「返回标题」）。 */
    DOWNLOAD_RETRY_PROMPT,

    /** 剧情/过场跳过确认弹窗（如「是否跳过剧情」→ 跳过/确认）。 */
    STORY_SKIP_CONFIRM,

    /** 剧情/过场动画界面（右上角「跳过」或「菜单」）。 */
    STORY_SKIP_ACTION,

    /** 兰德索尔杯赛马（选角色 / 开始 / 跳过 / 结束关闭）。 */
    LANDOSOL_CUP,

    /** 主页前通用弹窗/公告/签到/活动/结算提示（白名单安全按钮）。 */
    SAFE_DIALOG_DISMISS,

    /** 跨日登录的生日剧情通知，只点面板外缘。 */
    BIRTHDAY_STORY_UNLOCKED,

    /** 底部导航栏清晰可见「冒险」，用于从活动皮肤/剧情页等偏离页面回到主线。 */
    BOTTOM_NAV_ADVENTURE,

    /** 识别到高危/需人工确认界面（撤退/消费/实名/商店更新等），禁止自动点击。 */
    BLOCKED_DANGEROUS,

    /** 登录验证界面，仅等待用户操作，不保留 OCR 原文。 */
    MANUAL_VERIFICATION,

    /** OCR 已完成且无危险提示，但当前画面无已知可点按钮（如纯动画/新角色介绍）。 */
    NO_ACTIONABLE_BUTTON,
}

@Serializable
data class LabyrinthEntryRedundancyObservation(
    val kind: LabyrinthEntryRedundancyKind,
    val label: String,
    val targetRect: EntryPixelRect? = null,
    val targetText: String? = null,
    /** 下载弹窗同时出现「无语音」选项与「确认/下载」按钮时的第二步目标。 */
    val secondaryTargetRect: EntryPixelRect? = null,
    val secondaryTargetText: String? = null,
    /** 为 true 时仅允许在已观察到标题/加载/公告/主页等进入前阶段后执行，防止中途误触。 */
    val requiresPreLabyrinthContext: Boolean = false,
    val signature: String = "",
    val progressText: String? = null,
    val ocrSummary: String? = null,
    val capturedAtMillis: Long = Long.MIN_VALUE,
    val evidenceId: Long = 0L,
)

/**
 * Pure semantic classifier for pre-home entry redundancy screens using boxed OCR output.
 *
 * All spatial checks run in the 1920x1080 FIT reference coordinate system so rules behave
 * identically across 1920x1080, 1280x720, and ultrawide captures. Returned click targets remain
 * in exact frame pixel coordinates.
 */
object LabyrinthEntryRedundancyAnalyzer {
    private val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)
    private val LANDOSOL_CUP_CONTESTANT_RECT = EntryReferenceRect(560, 460, 160, 200)
    private val HOME_ADVENTURE_REF_RECT = EntryReferenceRect(1013, 940, 129, 134)

    private const val MIN_BOX_CONFIDENCE = 0.50f
    private const val MAX_SUMMARY_CHARS = 120
    private const val HOME_ADVENTURE_STRONG_SCORE = 0.72
    private const val BATTLE_MENU_VETO_SCORE = 0.45

    private val PROGRESS_PERCENT_REGEX = Regex("""\d{1,3}(?:\.\d+)?%""")
    private val PROGRESS_SIZE_REGEX = Regex("""\d+(?:\.\d+)?\s*(?:KB|MB|GB)\s*/\s*\d+(?:\.\d+)?\s*(?:KB|MB|GB)?""")
    private val SIZE_UNIT_REGEX = Regex("""\d+(?:\.\d+)?\s*(?:KB|MB|GB)""")

    private val MANUAL_VERIFICATION_KEYWORDS = listOf(
        "输入密码", "重新输入密码", "密码登录", "短信验证", "手机验证",
        "滑动验证", "滑块验证", "拖动滑块", "安全验证", "输入验证码",
        "验证码登录", "获取验证码", "重新获取", "短信验证码", "手机登录", "账号登录",
    )

    private val SCREEN_HARD_VETO_KEYWORDS = listOf(
        // 迷宫内撤退/失败确认弹窗，绝不能由入口冗余代点。
        "结束确认",
        "撤退",
        "无报酬",
        "有报酬",
        "放弃挑战",
        "退场确认",
        // 账号/实名页面。
        "注销账号",
        "删除账号",
        "解除绑定",
        "实名认证",
        "防沉迷",
        // 客户端大版本更新（需要跳转外部商店/官网，不可自动点）。
        "前往应用商店",
        "前往商店更新",
        "更新客户端",
        "前往官网",
        "下载最新版本",
        "前往更新",
    )

    private val SPENDING_OR_REDIRECT_KEYWORDS = listOf(
        "宝石",
        "钻石",
        "购买",
        "充值",
        "支付",
        "付款",
        "消费",
        "消耗",
        "抽取",
        "扭蛋",
        "退出游戏",
        "退出登录",
        "注销",
        "删除",
        "解绑",
        "撤退",
        "放弃",
        "是否前往",
        "前往礼物箱",
        "前往商店",
        "前往查看",
        "跳转到",
    )

    private val FORBIDDEN_BUTTON_EXACT = setOf(
        "取消",
        "不下载",
        "暂不下载",
        "稍后下载",
        "取消下载",
        "前往",
        "立即前往",
        "前往查看",
        "详情",
        "查看详情",
        "去看看",
        "购买",
        "立即购买",
        "充值",
        "抽取",
        "扭蛋",
        "退出",
        "退出游戏",
        "退出登录",
        "卸载",
        "删除",
        "注销",
        "撤退",
        "放弃",
        "返回标题",
        "回到标题",
        "前往更新",
        "更新客户端",
        "今日不再提示",
        "今天不再提示",
        "今日不再显示",
        "今天不再显示",
    )

    private val FORBIDDEN_BUTTON_SUBSTRINGS = listOf(
        "取消",
        "购买",
        "充值",
        "前往",
        "退出",
        "撤退",
        "放弃",
        "返回标题",
        "注销",
        "删除",
        "不下载",
        "不再提示",
    )

    private val DOWNLOAD_CONTEXT_KEYWORDS = listOf(
        "数据下载",
        "下载数据",
        "下载确认",
        "追加数据",
        "资源下载",
        "语音下载",
        "声音下载",
        "需要下载",
        "发现新数据",
        "数据更新",
        "更新数据",
        "下载语音",
        "下载资源",
        "下载以下",
        "下载全部",
        "批量下载",
        "无语音下载",
        "不下载语音",
        "不含语音",
        "下载新数据",
    )

    private val DOWNLOAD_NO_VOICE_EXACT = setOf(
        "无语音",
        "无语音下载",
        "不下载语音",
        "不含语音",
        "无声音",
        "不下载声音",
        "仅下载必要数据",
        "仅基本数据",
        "关闭语音",
        "语音关闭",
        "不下载", // Never matched due to forbidden check; kept excluded below.
    ) - setOf("不下载")

    private val DOWNLOAD_CONFIRM_PRIORITY = listOf(
        "开始下载",
        "确认下载",
        "立即下载",
        "下载",
        "确认",
        "确定",
        "OK",
        "同意",
        "继续",
    )

    private val DOWNLOAD_RETRY_CONTEXT_KEYWORDS = listOf(
        "下载失败",
        "数据下载失败",
        "重新下载",
        "获取数据失败",
        "连接超时",
        "连接失败",
        "通信错误",
        "网络错误",
        "网络异常",
        "再次尝试",
    )

    private val DOWNLOAD_RETRY_BUTTON_PRIORITY = listOf(
        "重试",
        "重新下载",
        "再次尝试",
        "重新连接",
        "再试一次",
        "确认",
        "确定",
        "OK",
    )

    private val DOWNLOAD_PROGRESS_STRICT_KEYWORDS = listOf(
        "正在下载",
        "下载中",
        "数据下载中",
        "资源下载中",
        "正在更新数据",
        "正在解压",
        "解压中",
        "DOWNLOADING",
    )

    private val DOWNLOAD_PROGRESS_SUPPORT_KEYWORDS = listOf(
        "数据下载",
        "下载数据",
        "资源更新",
        "数据更新",
        "正在更新",
        "更新中",
        "正在读取",
        "正在加载",
        "LOADING",
        "NOWLOADING",
        "请稍候",
        "请稍等",
        "切勿关闭",
        "不要关闭",
        "剩余",
        "下载",
    )

    private val STORY_SKIP_CONFIRM_KEYWORDS = listOf(
        "跳过剧情",
        "是否跳过",
        "要跳过",
        "确认跳过",
        "跳过此剧情",
        "跳过演出",
        "跳过动画",
        "跳过教程",
        "跳过开场",
        "剧情概要",
        "内容摘要",
    )

    private val STORY_SKIP_CONFIRM_BUTTON_PRIORITY = listOf(
        "跳过",
        "SKIP",
        "确认",
        "确定",
        "OK",
    )

    private val STORY_DIRECT_SKIP_EXACT = setOf(
        "跳过",
        "SKIP",
        "跳过剧情",
        "跳过动画",
        "跳过演出",
    )

    private val STORY_MENU_EXACT = setOf("菜单", "MENU")

    private val LANDOSOL_CUP_BUTTON_PRIORITY = listOf(
        "跳过",
        "SKIP",
        "关闭",
        "领取",
        "全部领取",
        "开始",
        "出赛",
        "确认",
        "确定",
        "OK",
        "下一步",
        "继续",
    )

    private val PURE_DISMISS_BUTTON_PRIORITY = listOf(
        "关闭",
        "关闭窗口",
        "知道了",
        "我知道了",
        "稍后再说",
        "以后再说",
        "暂不",
        "暂不更新",
        "不再提醒",
        "不再显示",
    )

    private val SAFE_DIRECT_ACTION_BUTTON_PRIORITY = listOf(
        "全部领取",
        "领取奖励",
        "领取",
        "收下",
        "返回主页",
        "回到主页",
        "进入游戏",
    )

    private val CONTEXT_CONFIRM_BUTTON_PRIORITY = listOf(
        "确认",
        "确定",
        "OK",
        "好的",
        "同意",
        "下一步",
        "继续",
        "开始",
    )

    private val SAFE_PRE_HOME_CONTEXT_KEYWORDS = listOf(
        "登录奖励",
        "每日登录",
        "特别登录",
        "签到",
        "奖励",
        "获得",
        "礼物",
        "公告",
        "通知",
        "维护",
        "活动",
        "更新",
        "生日",
        "结算",
        "排名",
        "竞技场",
        "公会战",
        "团队战",
        "露娜之塔",
        "提示",
        "系统",
        "欢迎",
        "回归",
        "称号",
        "剧情",
        "纪念",
        "日期",
        "赠送",
        "免费",
        "数据",
    )

    private val BOTTOM_NAV_COMPANION_LABELS = setOf(
        "我的主页",
        "主页",
        "角色",
        "剧情",
        "公会之家",
        "扭蛋",
        "菜单",
    )

    private data class ProjectedBox(
        val rawText: String,
        val norm: String,
        val confidence: Float,
        val frameRect: EntryPixelRect,
        val refCenterX: Double,
        val refCenterY: Double,
        val refWidth: Double,
        val refHeight: Double,
    )

    fun analyze(
        boxes: List<OcrRecognizedBox>,
        frameWidth: Int,
        frameHeight: Int,
        anchorScores: LabyrinthAnchorScores? = null,
        capturedAtMillis: Long = Long.MIN_VALUE,
        evidenceId: Long = 0L,
        unmatchedEventText: String? = null,
    ): LabyrinthEntryRedundancyObservation {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return LabyrinthEntryRedundancyObservation(
                kind = LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON,
                label = "无效画面尺寸",
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }
        val projected = projectBoxes(boxes, frameWidth, frameHeight)
        val fullText = projected.joinToString("|") { it.norm }
        if (MANUAL_VERIFICATION_KEYWORDS.any { fullText.contains(it) }) {
            return LabyrinthEntryRedundancyObservation(
                kind = LabyrinthEntryRedundancyKind.MANUAL_VERIFICATION,
                label = "检测到登录验证界面",
                signature = "manual-verification",
                ocrSummary = null,
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }
        val summary = buildSummary(projected)
        val baseSignature = buildSignature(projected)

        // 0A. Hard screen-level veto: never touch retreat/auth/store-update dialogs.
        SCREEN_HARD_VETO_KEYWORDS.firstOrNull { fullText.contains(it) }?.let { hit ->
            return LabyrinthEntryRedundancyObservation(
                kind = LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS,
                label = "检测到需人工确认界面（$hit）",
                signature = "blocked:$hit:$baseSignature",
                ocrSummary = summary,
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }

        // 0B. Yield "返回标题" dialogs cleanly to SessionBlockClassifier / RecoveryDomainModule.
        val hasReturnTitleButton = projected.any { box ->
            box.norm == "返回标题" || box.norm == "回到标题"
        }
        if (hasReturnTitleButton) {
            return LabyrinthEntryRedundancyObservation(
                kind = LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON,
                label = "交由会话恢复处理返回标题弹窗",
                signature = "yield-return-title:$baseSignature",
                ocrSummary = summary,
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }

        // The event crop can read the notification even when full-frame OCR misses its heading.
        // Keep the full-frame vetoes and never use an event option or a generic confirm target.
        val eventText = normalizeText(unmatchedEventText.orEmpty())
        val notice = "新的生日剧情已解锁"
        if (notice in fullText.replace("|", "") || notice in eventText) {
            val combined = fullText.replace("|", "") + eventText
            val blocked = (SPENDING_OR_REDIRECT_KEYWORDS + SCREEN_HARD_VETO_KEYWORDS +
                listOf("系列效果一览", "特别装备", "更新确认", "刷新确认", "返回标题")).any { it in combined }
            return LabyrinthEntryRedundancyObservation(
                kind = if (blocked) LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS
                    else LabyrinthEntryRedundancyKind.BIRTHDAY_STORY_UNLOCKED,
                label = if (blocked) "生日提示与其他弹窗冲突" else "点击外缘关闭生日剧情解锁提示",
                targetRect = if (blocked) null else ReferenceFitMapper.map(frameWidth, frameHeight,
                    STANDARD_REFERENCE, EntryReferenceRect(32, 536, 8, 8)),
                requiresPreLabyrinthContext = true,
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }

        // 1A. Download confirmation dialog (prefer no-voice option, then confirm/download).
        val hasDownloadContext = DOWNLOAD_CONTEXT_KEYWORDS.any { fullText.contains(it) } ||
            (fullText.contains("下载") &&
                (SIZE_UNIT_REGEX.containsMatchIn(fullText) ||
                    fullText.contains("语音") ||
                    fullText.contains("数据") ||
                    fullText.contains("资源") ||
                    fullText.contains("WIFI")))
        if (hasDownloadContext) {
            val noVoice = findNoVoiceButton(projected)
            val confirm = findPriorityButton(projected, DOWNLOAD_CONFIRM_PRIORITY, minRefY = 540.0, maxRefY = 980.0)
            if (noVoice != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT,
                    label = "数据下载弹窗：优先选择「${noVoice.rawText}」",
                    targetRect = noVoice.frameRect,
                    targetText = noVoice.rawText,
                    secondaryTargetRect = confirm?.frameRect,
                    secondaryTargetText = confirm?.rawText,
                    signature = "download:${noVoice.norm}:${confirm?.norm.orEmpty()}",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }
            if (confirm != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT,
                    label = "数据下载弹窗：点击「${confirm.rawText}」",
                    targetRect = confirm.frameRect,
                    targetText = confirm.rawText,
                    signature = "download:${confirm.norm}",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }
        }

        // 1B. Download / connection retry prompt (without 返回标题).
        val hasRetryContext = DOWNLOAD_RETRY_CONTEXT_KEYWORDS.any { fullText.contains(it) }
        if (hasRetryContext) {
            val retryButton = findPriorityButton(
                projected,
                DOWNLOAD_RETRY_BUTTON_PRIORITY,
                minRefY = 540.0,
                maxRefY = 980.0,
            )
            if (retryButton != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT,
                    label = "下载/连接异常弹窗：点击「${retryButton.rawText}」",
                    targetRect = retryButton.frameRect,
                    targetText = retryButton.rawText,
                    signature = "download-retry:${retryButton.norm}",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }
        }

        // 1C. Active download progress screen (wait without clicking, extend timeout budget).
        val progressText = extractDownloadProgressText(fullText)
        val hasStrictDownloadProgress = DOWNLOAD_PROGRESS_STRICT_KEYWORDS.any { fullText.contains(it) }
        val hasSupportedDownloadProgress = progressText != null &&
            DOWNLOAD_PROGRESS_SUPPORT_KEYWORDS.any { fullText.contains(it) }
        if (hasStrictDownloadProgress || hasSupportedDownloadProgress) {
            val suffix = progressText?.let { "（$it）" }.orEmpty()
            return LabyrinthEntryRedundancyObservation(
                kind = LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS,
                label = "正在下载游戏数据$suffix",
                signature = "downloading:${progressText.orEmpty()}",
                progressText = progressText,
                ocrSummary = summary,
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }

        // 2A. Story skip confirmation dialog.
        val hasStorySkipConfirmContext = STORY_SKIP_CONFIRM_KEYWORDS.any { fullText.contains(it) }
        if (hasStorySkipConfirmContext) {
            val skipConfirm = findPriorityButton(
                projected,
                STORY_SKIP_CONFIRM_BUTTON_PRIORITY,
                minRefY = 540.0,
                maxRefY = 980.0,
            )
            if (skipConfirm != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.STORY_SKIP_CONFIRM,
                    label = "跳过剧情确认：点击「${skipConfirm.rawText}」",
                    targetRect = skipConfirm.frameRect,
                    targetText = skipConfirm.rawText,
                    signature = "story-skip-confirm:${skipConfirm.norm}",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }
        }

        // 2B. Story/cutscene skip or top-right menu.
        val battleMenuScore = anchorScores?.get(EntryAnchorId.BATTLE_IN_PROGRESS_MENU_BUTTON) ?: 0.0
        val homeAdventureScore = anchorScores?.get(EntryAnchorId.HOME_ADVENTURE) ?: 0.0
        if (battleMenuScore < BATTLE_MENU_VETO_SCORE) {
            val directSkip = projected
                .filter { box ->
                    box.norm in STORY_DIRECT_SKIP_EXACT &&
                        ((box.refCenterX >= 1200.0 && box.refCenterY <= 260.0) ||
                            (box.refCenterX >= 1350.0 && box.refCenterY >= 840.0))
                }
                .maxByOrNull { it.confidence }
            if (directSkip != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.STORY_SKIP_ACTION,
                    label = "过场剧情：点击「${directSkip.rawText}」",
                    targetRect = directSkip.frameRect,
                    targetText = directSkip.rawText,
                    signature = "story-skip:${directSkip.norm}",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }

            if (homeAdventureScore < BATTLE_MENU_VETO_SCORE) {
                val topRightMenu = projected
                    .filter { box ->
                        box.norm in STORY_MENU_EXACT &&
                            box.refCenterX >= 1450.0 &&
                            box.refCenterY <= 180.0
                    }
                    .maxByOrNull { it.confidence }
                if (topRightMenu != null) {
                    return LabyrinthEntryRedundancyObservation(
                        kind = LabyrinthEntryRedundancyKind.STORY_SKIP_ACTION,
                        label = "过场剧情：打开「${topRightMenu.rawText}」以跳过",
                        targetRect = topRightMenu.frameRect,
                        targetText = topRightMenu.rawText,
                        requiresPreLabyrinthContext = true,
                        signature = "story-menu:${topRightMenu.norm}",
                        ocrSummary = summary,
                        capturedAtMillis = capturedAtMillis,
                        evidenceId = evidenceId,
                    )
                }
            }
        }

        // 3. Landosol Cup login mini-game.
        val isLandosolCup = fullText.contains("兰德索尔杯") ||
            (fullText.contains("赛马") &&
                listOf("出赛", "选择", "应援", "排名", "名次", "第1名", "奖励").any { fullText.contains(it) })
        if (isLandosolCup) {
            val cupSkip = projected
                .filter { box ->
                    (box.norm == "跳过" || box.norm == "SKIP") &&
                        box.refCenterX >= 1200.0 &&
                        box.refCenterY <= 260.0
                }
                .maxByOrNull { it.confidence }
            val cupButton = cupSkip ?: findPriorityButton(
                projected,
                LANDOSOL_CUP_BUTTON_PRIORITY,
                minRefY = 540.0,
                maxRefY = 1050.0,
            )
            if (cupButton != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.LANDOSOL_CUP,
                    label = "兰德索尔杯：点击「${cupButton.rawText}」",
                    targetRect = cupButton.frameRect,
                    targetText = cupButton.rawText,
                    signature = "landosol-cup:${cupButton.norm}",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }
            if (listOf("选择", "请选择", "应援", "参赛", "角色").any { fullText.contains(it) }) {
                val pickRect = ReferenceFitMapper.map(
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    referenceSize = STANDARD_REFERENCE,
                    referenceRect = LANDOSOL_CUP_CONTESTANT_RECT,
                )
                if (pickRect != null) {
                    return LabyrinthEntryRedundancyObservation(
                        kind = LabyrinthEntryRedundancyKind.LANDOSOL_CUP,
                        label = "兰德索尔杯：选择参赛角色",
                        targetRect = pickRect,
                        targetText = "参赛角色",
                        signature = "landosol-cup:pick-contestant",
                        ocrSummary = summary,
                        capturedAtMillis = capturedAtMillis,
                        evidenceId = evidenceId,
                    )
                }
            }
        }

        // 4. Safe pre-home dialogs (announcements, promo banners, login rewards, settlements).
        // Pure dismissal buttons ("关闭"/"知道了") stay safe even when a promo banner mentions gacha/packs.
        val pureDismiss = findPureDismissButton(projected)
        if (pureDismiss != null) {
            return LabyrinthEntryRedundancyObservation(
                kind = LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS,
                label = "主页前弹窗：点击「${pureDismiss.rawText}」",
                targetRect = pureDismiss.frameRect,
                targetText = pureDismiss.rawText,
                signature = "dismiss:${pureDismiss.norm}:${bucket(pureDismiss.refCenterX)}:${bucket(pureDismiss.refCenterY)}",
                ocrSummary = summary,
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }

        val spendingHit = SPENDING_OR_REDIRECT_KEYWORDS.firstOrNull { fullText.contains(it) }
        val confirmCandidate = findPriorityButton(
            projected,
            CONTEXT_CONFIRM_BUTTON_PRIORITY,
            minRefY = 540.0,
            maxRefY = 1040.0,
        )
        if (spendingHit != null) {
            if (confirmCandidate != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS,
                    label = "检测到消费/跳转敏感弹窗（$spendingHit），禁止自动确认",
                    signature = "blocked-confirm:$spendingHit:$baseSignature",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }
        } else {
            val safeDirectAction = findPriorityButton(
                projected,
                SAFE_DIRECT_ACTION_BUTTON_PRIORITY,
                minRefY = 540.0,
                maxRefY = 1050.0,
            )
            if (safeDirectAction != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS,
                    label = "主页前奖励/提示：点击「${safeDirectAction.rawText}」",
                    targetRect = safeDirectAction.frameRect,
                    targetText = safeDirectAction.rawText,
                    signature = "safe-action:${safeDirectAction.norm}",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }

            if (confirmCandidate != null) {
                val hasSafeContext = SAFE_PRE_HOME_CONTEXT_KEYWORDS.any { fullText.contains(it) }
                val hasCancelButton = projected.any { box ->
                    box.norm == "取消" && box.refCenterY in 540.0..1040.0
                }
                val centeredSingleButton = !hasCancelButton &&
                    confirmCandidate.refCenterX in 680.0..1240.0 &&
                    confirmCandidate.refCenterY in 620.0..980.0
                if (hasSafeContext || centeredSingleButton) {
                    return LabyrinthEntryRedundancyObservation(
                        kind = LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS,
                        label = "主页前提示窗：点击「${confirmCandidate.rawText}」",
                        targetRect = confirmCandidate.frameRect,
                        targetText = confirmCandidate.rawText,
                        requiresPreLabyrinthContext = !hasSafeContext,
                        signature = "safe-confirm:${confirmCandidate.norm}:${bucket(confirmCandidate.refCenterX)}:${bucket(confirmCandidate.refCenterY)}",
                        ocrSummary = summary,
                        capturedAtMillis = capturedAtMillis,
                        evidenceId = evidenceId,
                    )
                }
            }
        }

        // 5. Bottom navigation recovery when HOME_LEVEL was occluded or client landed on a sibling tab.
        val bottomNavBoxes = projected.filter { it.refCenterY >= 920.0 }
        val companionNavCount = bottomNavBoxes
            .mapNotNull { box -> BOTTOM_NAV_COMPANION_LABELS.firstOrNull { label -> box.norm == label } }
            .distinct()
            .size
        val adventureTab = bottomNavBoxes
            .filter { box -> box.norm == "冒险" && box.refCenterX in 840.0..1280.0 }
            .maxByOrNull { it.refCenterY }
        if (adventureTab != null && companionNavCount >= 2) {
            return LabyrinthEntryRedundancyObservation(
                kind = LabyrinthEntryRedundancyKind.BOTTOM_NAV_ADVENTURE,
                label = "底部导航可见「冒险」，回到主线入口",
                targetRect = adventureTab.frameRect,
                targetText = adventureTab.rawText,
                signature = "bottom-nav:adventure",
                ocrSummary = summary,
                capturedAtMillis = capturedAtMillis,
                evidenceId = evidenceId,
            )
        }
        if (homeAdventureScore >= HOME_ADVENTURE_STRONG_SCORE && companionNavCount >= 1) {
            val mappedAdventure = adventureTab?.frameRect ?: ReferenceFitMapper.map(
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                referenceSize = STANDARD_REFERENCE,
                referenceRect = HOME_ADVENTURE_REF_RECT,
            )
            if (mappedAdventure != null) {
                return LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.BOTTOM_NAV_ADVENTURE,
                    label = "底部导航锚点可见「冒险」，回到主线入口",
                    targetRect = mappedAdventure,
                    targetText = "冒险",
                    signature = "bottom-nav:adventure-anchor",
                    ocrSummary = summary,
                    capturedAtMillis = capturedAtMillis,
                    evidenceId = evidenceId,
                )
            }
        }

        return LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON,
            label = "未发现已知弹窗按钮",
            signature = "none:$baseSignature",
            ocrSummary = summary,
            capturedAtMillis = capturedAtMillis,
            evidenceId = evidenceId,
        )
    }

    private fun findNoVoiceButton(boxes: List<ProjectedBox>): ProjectedBox? = boxes
        .asSequence()
        .filter { box ->
            box.refCenterY in 360.0..960.0 &&
                !isForbiddenButton(box.norm) &&
                (box.norm in DOWNLOAD_NO_VOICE_EXACT ||
                    (box.norm.length <= 8 &&
                        (box.norm.contains("无语音") ||
                            box.norm.contains("不下载语音") ||
                            box.norm.contains("不含语音"))))
        }
        .sortedWith(
            compareByDescending<ProjectedBox> { it.norm in DOWNLOAD_NO_VOICE_EXACT }
                .thenByDescending { it.refCenterY }
                .thenByDescending { it.confidence },
        )
        .firstOrNull()

    private fun findPureDismissButton(boxes: List<ProjectedBox>): ProjectedBox? {
        for (label in PURE_DISMISS_BUTTON_PRIORITY) {
            val matches = boxes.filter { box ->
                box.norm == label &&
                    !isForbiddenButton(box.norm) &&
                    (box.refCenterY in 540.0..1050.0 ||
                        (box.refCenterX >= 1520.0 && box.refCenterY <= 220.0))
            }
            if (matches.isNotEmpty()) {
                return matches.minWithOrNull(
                    compareBy<ProjectedBox> { abs(it.refCenterX - 960.0) }
                        .thenByDescending { it.refCenterY },
                )
            }
        }
        return null
    }

    private fun findPriorityButton(
        boxes: List<ProjectedBox>,
        priority: List<String>,
        minRefY: Double,
        maxRefY: Double,
    ): ProjectedBox? {
        for (label in priority) {
            val matches = boxes.filter { box ->
                box.norm == label &&
                    !isForbiddenButton(box.norm) &&
                    box.refCenterY in minRefY..maxRefY
            }
            if (matches.isNotEmpty()) {
                // In two-button PCR dialogs, confirm/positive actions sit on the right side.
                return matches.maxWithOrNull(
                    compareBy<ProjectedBox> { it.refCenterX }
                        .thenBy { it.refCenterY }
                        .thenBy { it.confidence },
                )
            }
        }
        return null
    }

    private fun isForbiddenButton(norm: String): Boolean =
        norm in FORBIDDEN_BUTTON_EXACT || FORBIDDEN_BUTTON_SUBSTRINGS.any { norm.contains(it) }

    private fun extractDownloadProgressText(fullText: String): String? {
        val percent = PROGRESS_PERCENT_REGEX.find(fullText)?.value
        val sizePair = PROGRESS_SIZE_REGEX.find(fullText)?.value
        return when {
            percent != null && sizePair != null -> "$percent $sizePair"
            percent != null -> percent
            sizePair != null -> sizePair
            else -> null
        }
    }

    private fun projectBoxes(
        boxes: List<OcrRecognizedBox>,
        frameWidth: Int,
        frameHeight: Int,
    ): List<ProjectedBox> {
        val scale = minOf(
            frameWidth.toDouble() / STANDARD_REFERENCE.width,
            frameHeight.toDouble() / STANDARD_REFERENCE.height,
        )
        if (scale <= 0.0) return emptyList()
        val offsetX = (frameWidth - STANDARD_REFERENCE.width * scale) / 2.0
        val offsetY = (frameHeight - STANDARD_REFERENCE.height * scale) / 2.0
        return boxes.mapNotNull { box ->
            if (box.confidence < MIN_BOX_CONFIDENCE) return@mapNotNull null
            val raw = box.text.trim()
            val norm = normalizeText(raw)
            if (norm.isEmpty()) return@mapNotNull null
            val left = box.left.coerceIn(0, frameWidth - 1)
            val top = box.top.coerceIn(0, frameHeight - 1)
            val right = box.right.coerceIn(left + 1, frameWidth)
            val bottom = box.bottom.coerceIn(top + 1, frameHeight)
            val width = right - left
            val height = bottom - top
            if (width < 2 || height < 2) return@mapNotNull null
            val cx = left + width / 2.0
            val cy = top + height / 2.0
            ProjectedBox(
                rawText = raw,
                norm = norm,
                confidence = box.confidence,
                frameRect = EntryPixelRect(left, top, width, height),
                refCenterX = (cx - offsetX) / scale,
                refCenterY = (cy - offsetY) / scale,
                refWidth = width / scale,
                refHeight = height / scale,
            )
        }
    }

    private fun buildSummary(boxes: List<ProjectedBox>): String? {
        if (boxes.isEmpty()) return null
        val joined = boxes.joinToString(" | ") { it.rawText }.trim()
        if (joined.isEmpty()) return null
        return LogRedactor.redact(joined).take(MAX_SUMMARY_CHARS)
    }

    private fun buildSignature(boxes: List<ProjectedBox>): String =
        boxes.take(6).joinToString(",") { it.norm }.take(64)

    private fun bucket(refCoord: Double): Int = (refCoord / 40.0).toInt()

    internal fun normalizeText(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            if (ch.isWhitespace() || ch == '\u3000') continue
            val normalized = when (ch) {
                in '０'..'９' -> ('0'.code + (ch.code - '０'.code)).toChar()
                in 'Ａ'..'Ｚ' -> ('A'.code + (ch.code - 'Ａ'.code)).toChar()
                in 'ａ'..'ｚ' -> ('A'.code + (ch.code - 'ａ'.code)).toChar()
                in 'a'..'z' -> ch.uppercaseChar()
                '（' -> '('
                '）' -> ')'
                '％' -> '%'
                '．' -> '.'
                '／' -> '/'
                '：' -> ':'
                else -> ch
            }
            sb.append(normalized)
        }
        return sb.toString()
    }
}
