package com.zz.douyin

import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Test

class SparkSendLedgerTest {

    private val day = "2027-01-03"

    @Test
    fun `发送前SENDING同日SENT不再发`() {
        val ledger = SparkSendLedger()
        assertEquals(
            SparkSendLedger.Decision.ALLOW,
            ledger.beginSending(day, "c1", false, 1L),
        )
        assertEquals(SparkSendLedger.State.SENDING, ledger.stateOf(day, "c1"))
        assertEquals(
            SparkSendLedger.Decision.BLOCK_SENDING,
            ledger.beginSending(day, "c1", true, 2L),
        )
        ledger.mark(day, "c1", SparkSendLedger.State.SENT, 3L)
        assertEquals(
            SparkSendLedger.Decision.BLOCK_SENT,
            ledger.beginSending(day, "c1", true, 4L),
        )
        // 次日新账本可发
        assertEquals(
            SparkSendLedger.Decision.ALLOW,
            ledger.beginSending("2027-01-04", "c1", false, 5L),
        )
    }

    @Test
    fun `FAILED可重试UNKNOWN自动不重发手动只放行一次`() {
        val ledger = SparkSendLedger()
        ledger.beginSending(day, "c1", false, 1L)
        ledger.mark(day, "c1", SparkSendLedger.State.FAILED, 2L)
        assertEquals(
            SparkSendLedger.Decision.ALLOW,
            ledger.beginSending(day, "c1", false, 3L),
        )
        ledger.mark(day, "c1", SparkSendLedger.State.UNKNOWN, 4L)
        assertEquals(
            SparkSendLedger.Decision.BLOCK_UNKNOWN,
            ledger.beginSending(day, "c1", false, 5L),
        )
        assertEquals(
            SparkSendLedger.Decision.ALLOW,
            ledger.beginSending(day, "c1", true, 6L),
        )
        ledger.mark(day, "c1", SparkSendLedger.State.UNKNOWN, 7L)
        assertEquals(
            SparkSendLedger.Decision.BLOCK_UNKNOWN,
            ledger.beginSending(day, "c1", true, 8L),
        )
    }

    @Test
    fun `崩溃恢复SENDING转UNKNOWN且序列化往返`() {
        val ledger = SparkSendLedger()
        ledger.beginSending(day, "c1", false, 1L)
        ledger.beginSending(day, "c2", false, 1L)
        ledger.mark(day, "c2", SparkSendLedger.State.SENT, 2L)
        val props = Properties()
        ledger.writeTo(props, "send.")
        val restored = SparkSendLedger.readFrom(props, "send.")
        assertEquals(1, restored.recoverSendingToUnknown(3L))
        assertEquals(SparkSendLedger.State.UNKNOWN, restored.stateOf(day, "c1"))
        assertEquals(SparkSendLedger.State.SENT, restored.stateOf(day, "c2"))
        assertEquals(
            SparkSendLedger.Decision.BLOCK_UNKNOWN,
            restored.beginSending(day, "c1", false, 4L),
        )
    }
}
