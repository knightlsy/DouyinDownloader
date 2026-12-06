package com.knightlsy.douyin.data

/**
 * 解析环节的日志入口。
 *
 * ## 为什么不再自己存一份
 *
 * 以前这里是一个独立的内存环形缓冲（12 条），失败时把文本塞进错误弹窗；
 * 同时每条又同步抄进 [LogStore] —— 同一件事存两份，两边格式还不一样
 * （这里带相对耗时，那边带绝对时间戳），排查时要对两处。
 *
 * 现在只做转发：每条解析环节日志都进 [LogStore]，需要给用户看诊断文本时
 * 直接从统一日志里按 tag + 会话起点筛出来（[LogStore.dumpFiltered]）。
 * 观测只有一条路。
 */
object ParseDiag {

    /** 会话开始时间戳，用于判断诊断信息是否属于本次解析 */
    @Volatile
    var sessionStart: Long = 0
        private set

    /** 开始一轮新的解析会话。 */
    @Synchronized
    fun startSession() {
        sessionStart = System.currentTimeMillis()
        log("开始解析")
    }

    /** 记一条解析环节日志（进统一日志仓库）。 */
    @Synchronized
    fun log(msg: String) {
        LogStore.log("parse", msg)
    }

    /**
     * 取本次解析会话的诊断文本（换行分隔），没有时返回 null。
     *
     * 数据来自统一日志仓库，不再是本地缓冲 —— 所以内容和「设置 → 日志」里
     * 看到的那几行完全一致。
     */
    @Synchronized
    fun dump(): String? {
        val since = sessionStart
        if (since == 0L) return null
        return LogStore.dumpFiltered(tag = "parse", since = since, maxLines = 12)
    }
}
