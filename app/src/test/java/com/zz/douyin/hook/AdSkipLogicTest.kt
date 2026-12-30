package com.zz.douyin.hook

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdSkipLogicTest {

    class Request {
        @Suppress("unused")
        fun onEvent(name: String, data: JSONObject) = Unit
    }

    class PlainRequest {
        @Suppress("unused")
        fun onEvent(name: String) = Unit
    }

    abstract class Callback {
        abstract fun onDone(result: Any?)
    }

    class ConcreteCallback : Callback() {
        override fun onDone(result: Any?) = Unit
    }

    @Suppress("unused")
    class Impl {
        fun load(request: Request, callback: Callback) = Unit
        fun show(request: Request, callback: Callback) = Unit
        fun wrongCallback(request: Request, callback: ConcreteCallback) = Unit
        fun wrongRequest(request: PlainRequest, callback: Callback) = Unit
        fun wrongArity(request: Request) = Unit
        fun wrongReturn(request: Request, callback: Callback): Int = 0
    }

    class Aweme
    // 返回类型名须以 .Aweme 结尾才算锚点，本地假类不满足，见下方用例说明

    @Suppress("unused")
    class Cache {
        fun getter(): String = ""
        fun other(): Int = 0
    }

    @Test
    fun `形态匹配只选事件回调加抽象回调的void两参方法`() {
        val selected = AdSkipLogic.selectAdMethods(Impl::class.java.declaredMethods)
        assertEquals(setOf("load", "show"), selected.map { it.name }.toSet())
    }

    @Test
    fun `事件方法按签名找`() {
        assertEquals(
            "onEvent",
            AdSkipLogic.eventMethodOf(Request::class.java)?.name,
        )
        assertNull(AdSkipLogic.eventMethodOf(PlainRequest::class.java))
    }

    @Test
    fun `短剧锚点无Aweme返回方法时不注入`() {
        assertNull(AdSkipLogic.selectPlayletGetter(Cache::class.java.declaredMethods))
    }

    @Test
    fun `close延迟取5到120最大值并封顶30`() {
        assertEquals(1, AdSkipLogic.guessCloseDelaySeconds(intArrayOf()))
        assertEquals(1, AdSkipLogic.guessCloseDelaySeconds(intArrayOf(0, 3, 999)))
        assertEquals(15, AdSkipLogic.guessCloseDelaySeconds(intArrayOf(5, 15, 2)))
        assertEquals(30, AdSkipLogic.guessCloseDelaySeconds(intArrayOf(120)))
    }

    @Test
    fun `close完成标记全为true`() {
        val fields = AdSkipLogic.closeFields()
        assertTrue(fields.values.all { it })
        assertTrue(fields.containsKey("isEnded"))
        assertTrue(fields.containsKey("isRewarded"))
    }
}
