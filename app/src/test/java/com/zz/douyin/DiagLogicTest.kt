package com.zz.douyin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagLogicTest {

    @Test
    fun `锚点按候选数分级`() {
        assertEquals(DiagLogic.Anchor.NOT_FOUND, DiagLogic.classifyAnchor(0))
        assertEquals(DiagLogic.Anchor.UNIQUE, DiagLogic.classifyAnchor(1))
        assertEquals(DiagLogic.Anchor.AMBIGUOUS, DiagLogic.classifyAnchor(2))
        assertEquals(DiagLogic.Anchor.NOT_PROBED, DiagLogic.classifyAnchor(-1))
        assertEquals("锚点不唯一", DiagLogic.Anchor.AMBIGUOUS.label)
    }

    @Test
    fun `版本档区分实测兼容未知`() {
        assertEquals(DiagLogic.Tier.VERIFIED, DiagLogic.tierFor(410701L, true))
        assertEquals(DiagLogic.Tier.COMPAT, DiagLogic.tierFor(410800L, false))
        assertEquals(DiagLogic.Tier.UNKNOWN, DiagLogic.tierFor(-1L, false))
        assertTrue(DiagLogic.tierExplain(DiagLogic.Tier.COMPAT).contains("未实测"))
    }

    @Test
    fun `脱敏去掉链接长数字与凭据`() {
        val out = DiagLogic.redact(
            "失败 https://example.com/a?x=1 会话123456789 token=secretvalue 键 0123456789abcdef0123456789abcdef",
        )
        assertFalse(out.contains("example.com"))
        assertFalse(out.contains("123456789"))
        assertFalse(out.contains("secretvalue"))
        assertFalse(out.contains("0123456789abcdef"))
        assertTrue(out.contains("已脱敏"))
    }

    @Test
    fun `诊断导出含档位与回执且脱敏`() {
        val text = DiagLogic.buildExport(
            "41.8.0 (410800)", "1.32.4 (202)", DiagLogic.Tier.COMPAT, "01-03 00:40",
            listOf("✓ 长按下载入口 · 锚点唯一", "✗ 短剧广告跳过 · 锚点未找到：会话12345678"),
        )
        assertTrue(text.contains("兼容档"))
        assertTrue(text.contains("锚点唯一"))
        assertFalse(text.contains("12345678"))
    }
}
