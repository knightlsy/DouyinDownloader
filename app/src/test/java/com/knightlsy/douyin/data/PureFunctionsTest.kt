package com.knightlsy.douyin.data

import com.knightlsy.douyin.ui.extractUrl
import com.knightlsy.douyin.ui.formatBytes
import com.knightlsy.douyin.ui.formatCount
import com.knightlsy.douyin.ui.formatDuration
import com.knightlsy.douyin.ui.humanizeParseError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯函数与状态机判定单测（审查条目 43）：此前测试只覆盖解析层，
 * UrlExtractor/ErrorMessages/Format/VideoQuality/历史合并/逃生口判定全空白。
 */
class PureFunctionsTest {

    // ---------------- UrlExtractor ----------------

    @Test
    fun `分享文案里提取短链`() {
        assertEquals(
            "https://v.douyin.com/abc123/",
            extractUrl("复制打开抖音 https://v.douyin.com/abc123/ 看看"),
        )
    }

    @Test
    fun `已知域名优先于无关链接`() {
        assertEquals(
            "https://www.douyin.com/video/123456",
            extractUrl("https://example.com/x https://www.douyin.com/video/123456"),
        )
    }

    @Test
    fun `没有链接返回null`() {
        assertNull(extractUrl("纯文本没有链接"))
        assertNull(extractUrl(""))
    }

    // ---------------- ErrorMessages ----------------

    @Test
    fun `错误翻译不暴露原文`() {
        assertTrue(humanizeParseError("HTTP 403").contains("私密"))
        assertTrue(humanizeParseError("SocketTimeoutException: timeout").contains("超时"))
        assertTrue(humanizeParseError("Unable to resolve host").contains("网络"))
        assertEquals("解析失败，请稍后重试", humanizeParseError(null))
        assertEquals("解析失败，请稍后重试", humanizeParseError("weird internal"))
    }

    // ---------------- Format ----------------

    @Test
    fun `时长格式化`() {
        assertEquals("00:00", formatDuration(0))
        assertEquals("00:00", formatDuration(-5))
        assertEquals("01:05", formatDuration(65_000))
        assertEquals("59:59", formatDuration(3_599_000))
    }

    @Test
    fun `计数格式化`() {
        assertEquals("999", formatCount(999))
        assertEquals("1.5k", formatCount(1_500))
        assertEquals("1.7万", formatCount(17_000))
        assertEquals("3.2亿", formatCount(320_000_000))
    }

    @Test
    fun `字节格式化`() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("512 B", formatBytes(512))
        assertEquals("2 KB", formatBytes(2048))
        assertEquals("1.5 MB", formatBytes(1_572_864))
    }

    // ---------------- VideoQuality ----------------

    @Test
    fun `播放地址去水印并钉档位`() {
        val url = "https://x/playwm/?video_id=abc&ratio=720p"
        assertEquals(
            "https://x/play/?video_id=abc&ratio=1080p",
            VideoQuality.rewrite(url, "1080p"),
        )
    }

    @Test
    fun `无ratio参数时追加`() {
        assertEquals(
            "https://x/play/?video_id=abc&ratio=720p",
            VideoQuality.rewrite("https://x/play/?video_id=abc", "720p"),
        )
    }

    @Test
    fun `候选阶梯高清在前且去重`() {
        val candidates = VideoQuality.candidates("https://x/play/?video_id=abc&ratio=540p")
        assertEquals(3, candidates.size)
        assertTrue(candidates[0].contains("ratio=1080p"))
        assertTrue(candidates[2].contains("ratio=540p"))
        assertTrue(VideoQuality.candidates("").isEmpty())
    }

    @Test
    fun `extractVideoId`() {
        assertEquals("abc", VideoQuality.extractVideoId("https://x/?video_id=abc&ratio=720p"))
        assertNull(VideoQuality.extractVideoId("https://x/?ratio=720p"))
    }

    // ---------------- 日志脱敏 ----------------

    @Test
    fun `日志脱敏抹掉链接与长ID保留骨架`() {
        val raw = "12-23 01:00:00.000 I/HOOK [spark] 会话 1234567890123 " +
            "链接 https://v.douyin.com/abc/ token abcdefghijklmnopqrstuvwxyz012345"
        val redacted = LogStore.redact(raw)
        assertFalse(redacted.contains("1234567890123"))
        assertFalse(redacted.contains("douyin.com"))
        assertFalse(redacted.contains("abcdefghijklmnopqrstuvwxyz"))
        assertTrue(redacted.contains("[spark]"))
        assertTrue(redacted.contains("<url>"))
    }

    // ---------------- 历史合并 ----------------

    private fun item(id: String, contentId: String, time: Long,
                     type: ContentType = ContentType.VIDEO) =
        DownloadHistoryItem(
            id = id, contentId = contentId, title = "t", author = "a",
            coverUrl = "", contentType = type, originalUrl = "",
            downloadTime = time,
        )

    @Test
    fun `历史合并同作品留较新且倒序`() {
        val merged = mergeHistory(
            local = listOf(item("app-1", "1", 100), item("app-2", "2", 300)),
            remote = listOf(item("xposed-1", "1", 200)),
        )
        assertEquals(listOf("2", "1"), merged.map { it.contentId })
        assertEquals("xposed-1", merged[1].id)
    }

    @Test
    fun `历史合并同作品不同类型不互吃`() {
        val merged = mergeHistory(
            local = listOf(item("app-1", "1", 100, ContentType.VIDEO)),
            remote = listOf(item("xposed-1", "1", 200, ContentType.IMAGE_COLLECTION)),
        )
        assertEquals(2, merged.size)
    }

    // ---------------- 强制更新逃生口判定 ----------------

    @Test
    fun `逃生口窗口判定`() {
        val now = 1_000_000L
        assertFalse(ForceUpdateGuard.shouldPass(0L, "1.2.0", "1.2.0", now))
        assertTrue(ForceUpdateGuard.shouldPass(now + 1000, "1.2.0", "1.2.0", now))
        assertFalse(ForceUpdateGuard.shouldPass(now - 1, "1.2.0", "1.2.0", now))
        // 版本变了窗口作废
        assertFalse(ForceUpdateGuard.shouldPass(now + 1000, "1.2.0", "1.3.0", now))
        // 旧数据没记版本时不作废
        assertTrue(ForceUpdateGuard.shouldPass(now + 1000, "", "1.3.0", now))
    }

    @Test
    fun `逃生口失败阈值`() {
        assertFalse(ForceUpdateGuard.reachesThreshold(2))
        assertTrue(ForceUpdateGuard.reachesThreshold(3))
        assertTrue(ForceUpdateGuard.reachesThreshold(5))
    }
}
