package com.zz.douyin.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 下载候选治理纯逻辑单测（批次1 第 1/2 项，模块侧）。 */
class DownloadCandidatePolicyTest {

    @Test
    fun `explicit watermark urls are detected`() {
        assertTrue(DownloadCandidatePolicy.isExplicitWatermarkUrl(
            "https://www.douyin.com/aweme/v1/playwm/?video_id=x"))
        assertTrue(DownloadCandidatePolicy.isExplicitWatermarkUrl(
            "https://www.douyin.com/aweme/v1/play/?video_id=x&watermark=1"))
        assertFalse(DownloadCandidatePolicy.isExplicitWatermarkUrl(
            "https://cdn.example.com/video.mp4?watermark=0"))
        assertFalse(DownloadCandidatePolicy.isExplicitWatermarkUrl(null))
    }

    @Test
    fun `audio track urls are detected without query false positives`() {
        assertTrue(DownloadCandidatePolicy.isAudioTrackUrl(
            "https://cdn.example.com/audio/track.mp4"))
        assertTrue(DownloadCandidatePolicy.isAudioTrackUrl(
            "https://cdn.example.com/x.m4a?token=1"))
        assertFalse(DownloadCandidatePolicy.isAudioTrackUrl(
            "https://cdn.example.com/x.mp4?from=a.mp3"))
    }

    @Test
    fun `suspect transcode marker needs segment boundary`() {
        assertTrue(DownloadCandidatePolicy.isSuspectTranscodeUrl(
            "https://cdn.example.com/c000-ce/video.mp4"))
        assertFalse(DownloadCandidatePolicy.isSuspectTranscodeUrl(
            "https://cdn.example.com/xc000-cex/video.mp4"))
    }

    @Test
    fun `jpeg variants expand before heic originals`() {
        assertEquals(
            "https://cdn.example.com/a.jpeg?t=1",
            DownloadCandidatePolicy.jpegVariantUrl("https://cdn.example.com/a.heic?t=1"),
        )
        assertNull(DownloadCandidatePolicy.jpegVariantUrl("https://cdn.example.com/a.webp"))
        assertEquals(
            listOf(
                "https://cdn.example.com/a.jpeg",
                "https://cdn.example.com/a.heic",
                "https://cdn.example.com/b.jpg",
            ),
            DownloadCandidatePolicy.withJpegVariants(listOf(
                "https://cdn.example.com/a.heic",
                "https://cdn.example.com/b.jpg",
            )),
        )
    }
}
