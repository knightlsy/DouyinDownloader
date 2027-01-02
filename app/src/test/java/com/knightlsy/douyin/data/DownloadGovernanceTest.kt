package com.knightlsy.douyin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载候选治理单测（批次1 第 1/2 项）：明确水印/音轨排除、嫌疑流只降序、
 * bit_rate 编码序与 ByteVC1 退档、图集镜像与 jpeg 变体。
 */
class DownloadGovernanceTest {

    @Test
    fun `playwm与watermark1是明确水印流`() {
        assertTrue(DownloadGovernance.isExplicitWatermarkUrl(
            "https://www.douyin.com/aweme/v1/playwm/?video_id=x&ratio=720p"))
        assertTrue(DownloadGovernance.isExplicitWatermarkUrl(
            "https://www.douyin.com/aweme/v1/play/?video_id=x&watermark=1"))
        assertTrue(!DownloadGovernance.isExplicitWatermarkUrl(
            "https://www.douyin.com/aweme/v1/play/?video_id=x&watermark=0"))
        assertTrue(!DownloadGovernance.isExplicitWatermarkUrl(
            "https://v3-dy-o.zjcdn.com/abc/video.mp4"))
    }

    @Test
    fun `音轨地址被识别且query里的mp3不误判`() {
        assertTrue(DownloadGovernance.isAudioTrackUrl("https://cdn.example.com/audio/track.mp4"))
        assertTrue(DownloadGovernance.isAudioTrackUrl("https://cdn.example.com/x.m4a?token=1"))
        assertTrue(DownloadGovernance.isAudioTrackUrl("https://cdn.example.com/x?mime_type=audio%2fmp4"))
        assertTrue(!DownloadGovernance.isAudioTrackUrl("https://cdn.example.com/x.mp4?from=a.mp3"))
    }

    @Test
    fun `治理排除水印与音轨_嫌疑流只降尾不排除`() {
        val governed = DownloadGovernance.governVideoUrls(listOf(
            "https://cdn.example.com/c000-ce/video.mp4",
            "https://www.douyin.com/aweme/v1/playwm/?video_id=x",
            "https://cdn.example.com/audio/track.mp4",
            "https://cdn.example.com/normal/video.mp4",
            "https://cdn.example.com/normal/video.mp4",
            "",
            null,
        ))
        assertEquals(
            listOf(
                "https://cdn.example.com/normal/video.mp4",
                "https://cdn.example.com/c000-ce/video.mp4",
            ),
            governed,
        )
    }

    @Test
    fun `c000-ce子串不误伤正常文件名`() {
        assertTrue(!DownloadGovernance.isSuspectTranscodeUrl(
            "https://cdn.example.com/xc000-cex/video.mp4"))
        assertTrue(DownloadGovernance.isSuspectTranscodeUrl(
            "https://cdn.example.com/tos-cn-v-0015/c000-ce_720p.mp4"))
    }

    @Test
    fun `jpeg变体只改扩展名保留query`() {
        assertEquals(
            "https://cdn.example.com/img.jpeg?token=abc",
            DownloadGovernance.jpegVariantUrl("https://cdn.example.com/img.heic?token=abc"),
        )
        assertEquals(
            "https://cdn.example.com/img.jpeg",
            DownloadGovernance.jpegVariantUrl("https://cdn.example.com/img.AVIF"),
        )
        assertNull(DownloadGovernance.jpegVariantUrl("https://cdn.example.com/img.webp"))
        assertNull(DownloadGovernance.jpegVariantUrl("https://cdn.example.com/img?f=.heic"))
    }

    @Test
    fun `图集候选jpeg优先且heic变体排在原地址前`() {
        val ordered = DownloadGovernance.orderImageCandidates(listOf(
            "https://cdn.example.com/a.heic",
            "https://cdn.example.com/a.webp",
        ))
        assertEquals(
            listOf(
                "https://cdn.example.com/a.jpeg",
                "https://cdn.example.com/a.webp",
                "https://cdn.example.com/a.heic",
            ),
            ordered,
        )
        // 只有 heic 时变体打头，原地址兜底
        assertEquals(
            listOf("https://cdn.example.com/a.jpeg", "https://cdn.example.com/a.heic"),
            DownloadGovernance.orderImageCandidates(listOf("https://cdn.example.com/a.heic")),
        )
    }

    @Test
    fun `bit_rate最高档只有ByteVC1时退一档兼容编码在前`() {
        val video = VideoObj(bit_rate = listOf(
            BitRateObj(gear_name = "normal_1080_0", is_bytevc1 = 1,
                play_addr = UrlObj(url_list = listOf("https://cdn.example.com/1080-bytevc1.mp4"))),
            BitRateObj(gear_name = "normal_720_0",
                play_addr = UrlObj(url_list = listOf("https://cdn.example.com/720-h264.mp4"))),
            BitRateObj(gear_name = "normal_540_0", is_h265 = 1,
                play_addr = UrlObj(url_list = listOf("https://cdn.example.com/540-hevc.mp4"))),
        ))
        assertEquals(
            listOf(
                "https://cdn.example.com/720-h264.mp4",
                "https://cdn.example.com/540-hevc.mp4",
                "https://cdn.example.com/1080-bytevc1.mp4",
            ),
            bitRateCandidateUrls(video),
        )
    }

    @Test
    fun `bit_rate同档编码序H264先于HEVC先于ByteVC1`() {
        val video = VideoObj(bit_rate = listOf(
            BitRateObj(gear_name = "normal_720_0",
                play_addr = UrlObj(url_list = listOf("https://cdn.example.com/720-h264.mp4")),
                play_addr_265 = UrlObj(url_list = listOf("https://cdn.example.com/720-hevc.mp4")),
                play_addr_bytevc1 = UrlObj(url_list = listOf("https://cdn.example.com/720-bytevc1.mp4"))),
        ))
        assertEquals(
            listOf(
                "https://cdn.example.com/720-h264.mp4",
                "https://cdn.example.com/720-hevc.mp4",
                "https://cdn.example.com/720-bytevc1.mp4",
            ),
            bitRateCandidateUrls(video),
        )
    }

    @Test
    fun `bit_rate无高度条目在有明确档位时按音轨排除_全无高度不误杀`() {
        val withKnown = VideoObj(bit_rate = listOf(
            BitRateObj(gear_name = "audio_only",
                play_addr = UrlObj(url_list = listOf("https://cdn.example.com/track.mp4"))),
            BitRateObj(gear_name = "normal_720_0",
                play_addr = UrlObj(url_list = listOf("https://cdn.example.com/720.mp4"))),
        ))
        assertEquals(
            listOf("https://cdn.example.com/720.mp4"),
            bitRateCandidateUrls(withKnown),
        )
        val allUnknown = VideoObj(bit_rate = listOf(
            BitRateObj(gear_name = "gear_a",
                play_addr = UrlObj(url_list = listOf("https://cdn.example.com/a.mp4"))),
        ))
        assertEquals(
            listOf("https://cdn.example.com/a.mp4"),
            bitRateCandidateUrls(allUnknown),
        )
    }

    @Test
    fun `download_addr只收可去水印形态`() {
        val video = VideoObj(download_addr = UrlObj(url_list = listOf(
            "https://v3-douyinvod.com/abc/video.mp4",
            "https://www.douyin.com/aweme/v1/play/?video_id=x&watermark=1&ratio=720p",
        )))
        assertEquals(
            listOf("https://www.douyin.com/aweme/v1/play/?video_id=x&ratio=720p"),
            downloadAddrCandidateUrls(video),
        )
    }

    @Test
    fun `视频映射_水印play被排除后用bit_rate兜底且fallbacks不进阶梯`() {
        val item = ItemObj(
            aweme_id = "1", desc = "t",
            video = VideoObj(
                play_addr = UrlObj(url_list = listOf(
                    "https://www.douyin.com/aweme/v1/playwm/?video_id=x&ratio=720p",
                )),
                bit_rate = listOf(
                    BitRateObj(gear_name = "normal_720_0",
                        play_addr = UrlObj(url_list = listOf("https://cdn.example.com/720.mp4"))),
                ),
            ),
        )
        val info = item.toContentInfo(SaveQuality.MAX) as ContentInfo.Video
        // playwm 被治理排除，阶梯基底退到 bit_rate 档位；
        // 原始档位地址进 fallbacks 而不是画质阶梯。
        assertTrue(info.candidateUrls.all { !it.contains("playwm") })
        assertEquals(listOf("https://cdn.example.com/720.mp4"), info.fallbackUrls)
    }

    @Test
    fun `图集映射_watermark_free优先且download水印链不混入镜像`() {
        val item = ItemObj(
            aweme_id = "2", desc = "t",
            images = listOf(
                ImageObj(
                    url_list = listOf("https://cdn.example.com/a.webp"),
                    download_url_list = listOf("https://cdn.example.com/a-water.jpeg"),
                    watermark_free_download_url_list = listOf("https://cdn.example.com/a.heic"),
                ),
            ),
        )
        val info = item.toContentInfo(SaveQuality.MAX) as ContentInfo.ImageCollection
        assertEquals(1, info.imageUrls.size)
        val mirrors = info.imageCandidateUrls.single()
        assertTrue(mirrors.none { it.contains("a-water") })
        assertTrue(mirrors.contains("https://cdn.example.com/a.jpeg"))
        assertEquals(info.imageUrls.single(), mirrors.first())
    }
}
