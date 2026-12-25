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

    // ---------------- DownloadFailure ----------------

    @Test
    fun `下载失败分类分开过期网络画质`() {
        assertEquals(
            DownloadFailureKind.LINK_EXPIRED,
            classifyDownloadFailure("HTTP 403").kind,
        )
        assertTrue(classifyDownloadFailure("HTTP 403").shouldReparse)
        assertEquals(
            DownloadFailureKind.NETWORK,
            classifyDownloadFailure("SocketTimeoutException: timeout").kind,
        )
        assertEquals(
            DownloadFailureKind.NETWORK,
            classifyDownloadFailure("Unable to resolve host").kind,
        )
        assertEquals(
            DownloadFailureKind.QUALITY_UNAVAILABLE,
            classifyDownloadFailure("音频提取失败（该视频可能没有音轨）").kind,
        )
        assertEquals(
            DownloadFailureKind.WORK_UNAVAILABLE,
            classifyDownloadFailure("作品不存在").kind,
        )
        assertEquals(
            DownloadFailureKind.POLICY,
            classifyDownloadFailure("已设为仅 WiFi 下载，当前是移动网络").kind,
        )
        assertEquals(
            DownloadFailureKind.PARTIAL,
            classifyDownloadFailure("成功 8 张，失败 2 张").kind,
        )
        assertEquals(
            DownloadFailureKind.UNKNOWN,
            classifyDownloadFailure("weird internal").kind,
        )
        // 上游人话原样透传，只补分类
        assertEquals(
            "存储空间不足（可用约 10MB），清理后重试",
            classifyDownloadFailure("存储空间不足（可用约 10MB），清理后重试").message,
        )
    }

    // ---------------- 作者聚合 ----------------

    @Test
    fun `作者聚合按sec_uid精确匹配且补无sec_uid同名记录`() {
        fun item(author: String, secUid: String) = DownloadHistoryItem(
            id = "app-1-video", contentId = "1", title = "t", author = author,
            coverUrl = "", contentType = ContentType.VIDEO, originalUrl = "",
            downloadTime = 0L, authorSecUid = secUid,
        )
        val filter = AuthorFilter("小明", "sec-a")
        assertTrue(matchesAuthor(item("小明", "sec-a"), filter))
        // 同名不同人（sec_uid 不同）不混进来
        assertFalse(matchesAuthor(item("小明", "sec-b"), filter))
        // 模块记录采不到 sec_uid：按名精确补进来
        assertTrue(matchesAuthor(item("小明", ""), filter))
        assertFalse(matchesAuthor(item("小明同学", ""), filter))
        // 无 sec_uid 的过滤只认精确名，不做子串
        val byName = AuthorFilter("小明")
        assertTrue(matchesAuthor(item("小明", "sec-x"), byName))
        assertFalse(matchesAuthor(item("小明同学", ""), byName))
    }

    // ---------------- 入口失效指纹 ----------------

    @Test
    fun `入口失效指纹稳定且随版本变化`() {
        fun fp(downloaderCode: Int, douyinCode: Long) =
            EntryFailureReporter.fingerprint(
                entry = "长按下载入口", stage = "install", category = "",
                douyinVersion = "41.7.0", douyinVersionCode = douyinCode,
                downloaderVersion = "1.30.0",
                downloaderVersionCode = downloaderCode,
                actualMethod = "", expectedMethod = "feed long press panel",
                exceptionType = "java.lang.NoSuchMethodError",
            )
        assertEquals(fp(196, 410701L), fp(196, 410701L))
        // 下载器升级后同失效重新上报（看修复是否生效）
        assertTrue(fp(196, 410701L) != fp(197, 410701L))
        // 抖音升级后是新指纹（新版预警）
        assertTrue(fp(196, 410701L) != fp(196, 410801L))
        assertEquals(64, fp(196, 410701L).length)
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
    fun `历史合并同作品不同来源不互吃`() {
        val merged = mergeHistory(
            local = listOf(item("app-1", "1", 100), item("app-2", "2", 300)),
            remote = listOf(item("xposed-1", "1", 200)),
        )
        assertEquals(listOf("app-2", "xposed-1", "app-1"), merged.map { it.id })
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
