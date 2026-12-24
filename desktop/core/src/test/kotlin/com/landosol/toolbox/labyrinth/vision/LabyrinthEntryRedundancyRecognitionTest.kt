package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.desktop.shared.OcrRecognizedBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthEntryRedundancyRecognitionTest {
    private fun box(
        text: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        confidence: Float = 0.95f,
    ) = OcrRecognizedBox(left, top, right, bottom, text, confidence)

    @Test
    fun `typed SMS form keeps manual verification after input placeholders disappear`() {
        for (label in listOf("验证码登录", "获取验证码", "重新获取", "短信验证码", "手机登录", "账号登录")) {
            val result = LabyrinthEntryRedundancyAnalyzer.analyze(
                boxes = listOf(
                    box(label, 860, 265, 1060, 315),
                    box("13800138000", 680, 390, 1240, 445),
                    box("492817", 680, 510, 1240, 565),
                    box("关闭", 610, 710, 860, 780),
                    box("确认", 1060, 710, 1310, 780),
                ),
                frameWidth = 1920, frameHeight = 1080, capturedAtMillis = 1_000L, evidenceId = 1L,
            )
            assertEquals(label, LabyrinthEntryRedundancyKind.MANUAL_VERIFICATION, result.kind)
            assertNull(result.ocrSummary)
            assertNull(result.targetRect)
        }
    }

    @Test
    fun `download prompt prioritizes no-voice option and retains secondary confirm button`() {
        val result = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("数据下载", 860, 265, 1060, 315),
                box("需要下载约 185.2 MB 的数据，建议使用 Wi-Fi", 610, 390, 1310, 445),
                box("有语音", 640, 520, 820, 580),
                box("无语音", 1100, 520, 1280, 580),
                box("取消", 610, 710, 860, 780),
                box("确认", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
            capturedAtMillis = 1_000L,
            evidenceId = 1L,
        )

        assertEquals(LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT, result.kind)
        assertEquals("无语音", result.targetText)
        assertEquals(1100, result.targetRect?.left)
        assertEquals("确认", result.secondaryTargetText)
        assertEquals(1060, result.secondaryTargetRect?.left)
    }

    @Test
    fun `download prompt falls back to confirm or download and never picks cancel or decline`() {
        val result = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("数据更新", 860, 265, 1060, 315),
                box("发现新数据 42.3MB，是否下载？", 660, 420, 1260, 470),
                box("不下载", 610, 710, 860, 780),
                box("下载", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )

        assertEquals(LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT, result.kind)
        assertEquals("下载", result.targetText)
        assertNull(result.secondaryTargetRect)
    }

    @Test
    fun `app store client update prompt is blocked as dangerous`() {
        val result = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("发现新版本，请前往应用商店更新客户端", 560, 410, 1360, 470),
                box("取消", 610, 710, 860, 780),
                box("确认", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )

        assertEquals(LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS, result.kind)
        assertNull(result.targetRect)
    }

    @Test
    fun `download progress screen extracts progress text without emitting a click target`() {
        val result = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("正在下载数据，请稍候", 700, 920, 1220, 965),
                box("42.5% 85.0MB/200.0MB", 760, 990, 1160, 1030),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )

        assertEquals(LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS, result.kind)
        assertNull(result.targetRect)
        assertEquals("42.5% 85.0MB/200.0MB", result.progressText)
    }

    @Test
    fun `download retry prompt clicks retry while return-to-title yields to session recovery`() {
        val retry = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("错误提示", 860, 265, 1060, 315),
                box("数据下载失败，请检查网络后重试", 640, 440, 1280, 495),
                box("重试", 820, 705, 1100, 775),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT, retry.kind)
        assertEquals("重试", retry.targetText)

        val returnTitle = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("错误提示", 860, 265, 1060, 315),
                box("连接失败，请返回标题画面", 660, 440, 1260, 495),
                box("返回标题", 760, 695, 1160, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON, returnTitle.kind)
        assertNull(returnTitle.targetRect)
    }

    @Test
    fun `story cutscene handles top-right menu, direct skip, and skip confirmation dialog`() {
        val menu = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(box("菜单", 1740, 25, 1880, 85)),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.STORY_SKIP_ACTION, menu.kind)
        assertEquals("菜单", menu.targetText)
        assertTrue(menu.requiresPreLabyrinthContext)

        // Battle in-progress menu anchor must veto top-right menu.
        val battleVeto = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(box("菜单", 1740, 25, 1880, 85)),
            frameWidth = 1920,
            frameHeight = 1080,
            anchorScores = LabyrinthAnchorScores(mapOf(EntryAnchorId.BATTLE_IN_PROGRESS_MENU_BUTTON to 0.88)),
        )
        assertEquals(LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON, battleVeto.kind)

        val skip = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("菜单", 1740, 25, 1880, 85),
                box("跳过", 1540, 25, 1680, 85),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.STORY_SKIP_ACTION, skip.kind)
        assertEquals("跳过", skip.targetText)
        assertFalse(skip.requiresPreLabyrinthContext)

        val confirm = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("跳过剧情", 850, 265, 1070, 315),
                box("是否跳过当前剧情？", 720, 420, 1200, 470),
                box("取消", 610, 710, 860, 780),
                box("跳过", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.STORY_SKIP_CONFIRM, confirm.kind)
        assertEquals("跳过", confirm.targetText)
        assertEquals(1060, confirm.targetRect?.left)
    }

    @Test
    fun `landosol cup picks contestant on selection page and skips or closes afterward`() {
        val pick = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("兰德索尔杯", 780, 70, 1140, 130),
                box("请选择参赛角色", 740, 180, 1180, 230),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.LANDOSOL_CUP, pick.kind)
        assertNotNull(pick.targetRect)

        val close = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("兰德索尔杯", 780, 70, 1140, 130),
                box("第1名奖励", 760, 420, 1160, 470),
                box("关闭", 820, 880, 1100, 955),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.LANDOSOL_CUP, close.kind)
        assertEquals("关闭", close.targetText)
    }

    @Test
    fun `safety guards allow close on promo banners but block retreat, spending, and redirect confirms`() {
        // Gacha/pack promo banner with 前往 + 关闭 -> safely clicks 关闭.
        val promo = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("新角色扭蛋与宝石礼包发售中！", 540, 240, 1380, 310),
                box("今日不再提示", 700, 840, 920, 885),
                box("前往扭蛋", 1120, 910, 1360, 985),
                box("关闭", 820, 910, 1100, 985),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS, promo.kind)
        assertEquals("关闭", promo.targetText)

        // Spending confirmation with 取消 + 确认 -> blocked!
        val spending = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("购买确认", 860, 265, 1060, 315),
                box("是否消耗 1500 宝石购买礼包？", 640, 430, 1280, 485),
                box("取消", 610, 710, 860, 780),
                box("确认", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS, spending.kind)
        assertNull(spending.targetRect)

        // Leftover labyrinth retreat confirmation -> hard veto!
        val retreat = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("结束确认", 860, 265, 1060, 315),
                box("撤退（无报酬）", 700, 430, 1220, 485),
                box("取消", 610, 710, 860, 780),
                box("确认", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS, retreat.kind)

        // Redirect prompt "是否前往礼物箱" -> blocked!
        val redirect = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("提示", 880, 265, 1040, 315),
                box("有未领取礼物，是否前往礼物箱？", 620, 430, 1300, 485),
                box("取消", 610, 710, 860, 780),
                box("确认", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS, redirect.kind)
    }

    @Test
    fun `unknown two-button dialog never guesses confirm while centered single-button notice requires pre-labyrinth context`() {
        val unknownTwoButton = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("某个未识别说明", 760, 420, 1160, 470),
                box("取消", 610, 710, 860, 780),
                box("确认", 1060, 710, 1310, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON, unknownTwoButton.kind)

        val singleCentered = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("请阅读以下说明", 760, 420, 1160, 470),
                box("确认", 820, 710, 1100, 780),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        assertEquals(LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS, singleCentered.kind)
        assertTrue(singleCentered.requiresPreLabyrinthContext)
    }

    @Test
    fun `bottom navigation adventure recovery works at 720p and requires companion tabs`() {
        val recovered720p = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(
                box("我的主页", 40, 650, 160, 705),
                box("角色", 230, 650, 330, 705),
                box("剧情", 420, 650, 520, 705),
                box("冒险", 665, 650, 765, 705),
                box("菜单", 1120, 650, 1220, 705),
            ),
            frameWidth = 1280,
            frameHeight = 720,
        )
        assertEquals(LabyrinthEntryRedundancyKind.BOTTOM_NAV_ADVENTURE, recovered720p.kind)
        assertEquals("冒险", recovered720p.targetText)
        assertEquals(665, recovered720p.targetRect?.left)

        // Lone "冒险" without companion bottom nav tabs must not fire.
        val loneWord = LabyrinthEntryRedundancyAnalyzer.analyze(
            boxes = listOf(box("冒险", 665, 650, 765, 705)),
            frameWidth = 1280,
            frameHeight = 720,
        )
        assertEquals(LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON, loneWord.kind)
    }
}
