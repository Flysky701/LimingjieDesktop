package com.landosol.toolbox.labyrinth.vision

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthShopRefreshDialogTest {
    @Test
    fun `disconnect 6002 keywords flag error prompt and never authorize shop refresh`() {
        for (text in listOf("错误码 ６００２", "连接中断", "回到标题界面")) {
            val dialog = LabyrinthShopRefreshDialogText.parseRegions("更新确认 $text", 2, "300", 2)
            assertTrue(text, dialog.isErrorPrompt)
            assertFalse(dialog.authorizesRefresh(300))
        }
        assertFalse(LabyrinthShopRefreshDialogText.parse("余额 160020").isErrorPrompt)
    }
}
