package com.knightlsy.douyin.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 审查 22/30：多链接识别、链接模式补全、非抖音链接不误吞。 */
class UrlExtractorTest {

    @Test
    fun `多条链接按出现顺序全部提取并去重`() {
        val text = "看这个 https://v.douyin.com/aaa/ 还有 https://www.douyin.com/video/123 " +
            "重复 https://v.douyin.com/aaa/"
        assertEquals(
            listOf("https://v.douyin.com/aaa/", "https://www.douyin.com/video/123"),
            extractUrls(text),
        )
    }

    @Test
    fun `补全 m站与无www与share路径`() {
        assertEquals(
            "https://m.douyin.com/share/video/456/",
            extractUrl("链接 https://m.douyin.com/share/video/456/ 好看"),
        )
        assertEquals(
            "https://douyin.com/video/789",
            extractUrl("https://douyin.com/video/789"),
        )
        assertEquals(
            "https://www.tiktok.com/@user/video/111",
            extractUrl("https://www.tiktok.com/@user/video/111"),
        )
    }

    @Test
    fun `非抖音链接不误吞`() {
        assertNull(extractUrl("https://example.com/video/123"))
        assertNull(extractUrl("https://douyin.com.evil.com/video/123"))
        assertNull(extractUrl("https://evil-douyin.com/video/123"))
    }

    @Test
    fun `分享文案尾随标点不粘进链接`() {
        assertEquals(
            "https://v.douyin.com/xyz/",
            extractUrl("复制打开抖音 https://v.douyin.com/xyz/，看看"),
        )
    }
}
