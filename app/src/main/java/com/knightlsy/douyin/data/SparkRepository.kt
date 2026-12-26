package com.knightlsy.douyin.data

import android.content.Context
import com.zz.douyin.SparkStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * 续火花的数据层（App 侧）。
 *
 * ## 数据从哪来
 *
 * hook 在抖音进程里读到会话与火花状态，通过广播送到本应用，
 * [com.zz.douyin.SparkReceiver] 落盘。这里只负责读盘 + 解析。
 *
 * ## 一个关键词：真实状态
 *
 * 列表上的徽章**永远是抖音怎么说**，不是我们推断的。规则只决定「谁被自动续」，
 * 绝不改写状态文本。用户看到「3 天后消失」就必须真的是 3 天后消失 ——
 * 这是这个功能唯一不能出错的地方，否则用户会按错误的倒计时做决策。
 */
object SparkRepository {

    /** 快照里的一条会话。字段对应 hook 侧的单字母缩写键。 */
    data class Session(
        val id: String,
        val name: String,
        val isGroup: Boolean,
        val state: Int,
        val days: Int,
        val stateText: String,
        val lastMessageAt: Long,
    ) {
        val kind: SparkKind
            get() = SparkKind.of(state, stateText)

        /** 该会话是否「需要续」——只看状态，规则门槛在 hook 侧判断。 */
        val needsRenew: Boolean
            get() = state == 2 || state == 3
    }

    /**
     * 火花状态。
     *
     * 判定口径和 hook 侧的 [com.zz.douyin.SparkImBridge] 保持一致：
     * state >= 1 有火花，1 = 已燃，2 = 待互动，3 = 断了的重燃倒计时。
     */
    enum class SparkKind(val label: String) {
        LIT("已燃"),
        WAITING("待发"),
        RELIGHT("重燃中"),
        RELIGHT_VANISH("待重燃"),
        NONE("无火花"),
        ;

        companion object {
            fun of(state: Int, stateText: String): SparkKind = when {
                state == 1 -> LIT
                state == 3 && stateText.isNotEmpty() -> RELIGHT_VANISH
                state == 3 -> RELIGHT
                state == 2 -> WAITING
                else -> NONE
            }
        }
    }

    /** 一轮执行的摘要。 */
    data class RunDetail(
        val name: String,
        val ok: Boolean?,
        val error: String,
        val skip: String,
        val retry: Int,
    )

    data class RunResult(
        val scanned: Int,
        val candidates: Int,
        val sent: Int,
        val failed: Int,
        val aborted: Boolean,
        val at: Long,
        val detail: List<RunDetail> = emptyList(),
    )

    /**
     * 读会话快照。
     *
     * 读不到时返回空列表 —— 空表示「还没刷新过」，UI 要区分「没数据」和「真的没有会话」。
     */
    fun loadSessions(context: Context): List<Session> {
        val raw = SparkStore.readSnapshot(context)
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            // 同 id 去重（保留先出现的一条）：列表以 id 为 key，
            // 重复 id 会让 LazyColumn 直接崩
            val seen = HashSet<String>()
            buildList {
                for (i in 0 until array.length()) {
                    val o = array.optJSONObject(i) ?: continue
                    val id = o.optString("id", "")
                    if (id.isEmpty() || !seen.add(id)) continue
                    add(
                        Session(
                            id = id,
                            name = o.optString("n", "").ifBlank { "未命名会话" },
                            isGroup = o.optInt("g", 0) == 1,
                            state = o.optInt("s", -1),
                            days = o.optInt("d", 0),
                            stateText = o.optString("t", ""),
                            lastMessageAt = o.optLong("lm", 0L),
                        )
                    )
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** 读最近的执行流水（最新在前）。 */
    fun loadResults(context: Context, limit: Int = 20): List<RunResult> {
        return SparkStore.readResults(context, limit).mapNotNull { line ->
            try {
                val o = JSONObject(line)
                RunResult(
                    scanned = o.optInt("scanned", 0),
                    candidates = o.optInt("candidates", 0),
                    sent = o.optInt("sent", 0),
                    failed = o.optInt("failed", 0),
                    aborted = o.optBoolean("aborted", false),
                    at = o.optLong("at", 0L),
                    detail = parseDetail(o.optString("detail", "")),
                )
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun parseDetail(raw: String): List<RunDetail> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    add(
                        RunDetail(
                            name = d.optString("n", "未命名会话"),
                            ok = if (d.has("ok")) d.optBoolean("ok") else null,
                            error = d.optString("e", ""),
                            skip = d.optString("skip", ""),
                            retry = d.optInt("retry", 0),
                        )
                    )
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clearResults(context: Context) {
        SparkStore.clearResults(context)
    }
}
