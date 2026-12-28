package com.knightlsy.douyin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParseFailureReporterTest {

    @Test
    fun reasonCodeClassifies() {
        assertEquals("timeout", ParseFailureReporter.reasonCode("解析超时（25 秒）"))
        assertEquals("network", ParseFailureReporter.reasonCode("网络连接失败，请检查网络后重试"))
        assertEquals("parse_failed", ParseFailureReporter.reasonCode("作品可能已被删除"))
    }

    @Test
    fun payloadCarriesLinkAndVersionsAndManualMark() {
        val payload = ParseFailureReporter.buildPayload(
            message = "解析超时",
            link = "https://v.douyin.com/abc/",
            appVersion = "1.32.3",
            appVersionCode = 201,
            douyinVersion = "41.7.0",
            douyinVersionCode = 410701,
        )
        assertEquals("app_parse", payload["entry"])
        assertEquals("parse", payload["stage"])
        assertEquals("manual_timeout", payload["exception_type"])
        assertEquals("https://v.douyin.com/abc/", payload["link"])
        assertEquals("1.32.3", payload["app_version"])
        assertEquals(201, payload["app_version_code"])
        assertEquals("41.7.0", payload["douyin_version"])
        assertEquals(410701L, payload["douyin_version_code"])
    }

    @Test
    fun payloadOmitsUnknownDouyinCodeAndCapsLink() {
        val payload = ParseFailureReporter.buildPayload(
            message = "解析失败",
            link = "https://example.com/" + "a".repeat(600),
            appVersion = "1.32.3",
            appVersionCode = 201,
            douyinVersion = "",
            douyinVersionCode = 0,
        )
        assertNull(payload["douyin_version_code"])
        assertTrue((payload["link"] as String).length <= 500)
    }
}
