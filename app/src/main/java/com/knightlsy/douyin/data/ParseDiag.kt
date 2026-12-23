package com.knightlsy.douyin.data

/**
 * 解析环节的日志入口。
 *
 * 只做转发进 [LogStore]（理由见旧版注释：同一件事不存两份）。
 *
 * ## generation（审查 12）
 *
 * 旧版是全局单会话：旧解析还没结束、新解析已开始时，两轮日志混在同一
 * 时间窗里，dump() 取到的诊断互相串话。现在每轮解析有递增 generation，
 * 日志行带 `[#N]` 前缀；调用方把本轮 generation 传给 [log]/[dump]，
 * 旧轮迟到的日志不会污染新轮诊断。没传 generation 的旧调用点按当前轮记。
 */
object ParseDiag {

    /** 会话开始时间戳，用于判断诊断信息是否属于本次解析 */
    @Volatile
    var sessionStart: Long = 0
        private set

    @Volatile
    private var generation: Int = 0

    /** 当前轮次号（没开过会话时为 0）。 */
    fun currentGeneration(): Int = generation

    /** 开始一轮新的解析会话，返回本轮 generation。 */
    @Synchronized
    fun startSession(): Int {
        sessionStart = System.currentTimeMillis()
        generation += 1
        log("开始解析", generation)
        return generation
    }

    /** 记一条解析环节日志（进统一日志仓库），带轮次前缀。 */
    @Synchronized
    fun log(msg: String, gen: Int = generation) {
        LogStore.log("parse", "[#$gen] $msg")
    }

    /**
     * 取指定轮次的诊断文本（换行分隔），没有时返回 null。
     * 只保留带本轮 `[#N]` 前缀的行，旧轮迟到日志不串进来。
     */
    @Synchronized
    fun dump(gen: Int = generation): String? {
        val since = sessionStart
        if (since == 0L || gen == 0) return null
        val all = LogStore.dumpFiltered(tag = "parse", since = since, maxLines = 60) ?: return null
        val prefix = "[#$gen] "
        val mine = all.lineSequence().filter { it.contains(prefix) }.toList()
        return mine.takeLast(12).joinToString("\n").ifBlank { null }
    }
}
