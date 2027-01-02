package com.zz.douyin.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HookTransactionTest {

    @Test
    fun `回滚逆序且失败不中断其余`() {
        val order = mutableListOf<String>()
        val tx = HookTransaction("测试功能")
        tx.add("a") { order.add("a") }
        tx.add("b") { throw IllegalStateException("boom") }
        tx.add("c") { order.add("c") }
        val lines = tx.rollback()
        assertEquals(listOf("c", "a"), order)
        assertEquals(3, lines.size)
        assertTrue(lines[1].contains("卸载失败"))
        // 重复回滚无操作
        assertTrue(tx.rollback().isEmpty())
    }
}
