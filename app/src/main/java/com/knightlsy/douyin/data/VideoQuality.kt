package com.knightlsy.douyin.data

/**
 * 视频清晰度处理。
 *
 * 背景（2026-10 实测）：
 * 抖音 web 接口对同一条视频的清晰度由播放地址里的 `ratio` 参数决定，
 * 服务端按档位下发，**不是**由前端选择多个 bit_rate 数组（分享页的
 * `video.bit_rate` 恒为 null）。实测同一条 4K 源（2160x3840）的视频：
 *
 * | ratio            | 实际下发 | 大小      |
 * |------------------|----------|-----------|
 * | 480p             | 480p     | 2.9 MB    |
 * | 540p             | 540p     | 1.9 MB    |
 * | 720p             | 720p     | 2.2 MB    |
 * | 1080p 及以上      | 1080p    | 2.9 MB（封顶）|
 *
 * 即：web 接口最高只给到 **1080p**，再高的档位（1440p/2160p/4k/origin）
 * 都返回同一个 1080p 文件。源视频即使是 4K，web 端也拿不到 4K —— 这是
 * 接口侧限制，不是我们没找对参数（已穷举 ratio/域名/媒体类型验证）。
 *
 * `playwm`（带水印）路径不受 ratio 影响，恒返回 720p 带水印版本，
 * 所以必须走 `play`（无水印）路径。
 *
 * ## 保存画质（首页统计条 / 设置页共用同一选择）
 *
 * 应用内（粘贴分享链接）下载按 [SaveQuality] 生成候选并逐档降级，
 * 下载时依次尝试，首个可用的即采用，避免某个档位不可用时整个下载失败：
 *
 * | 选择       | 候选序列（ratio）        | 说明 |
 * |------------|--------------------------|------|
 * | 跟随抖音   | 原地址 ratio（不改）     | 只去水印（playwm→play、删 watermark 参数） |
 * | 最高可用   | 1080p → 720p → 540p     | web 接口封顶 1080p，与改版前固定阶梯一致（默认） |
 * | 1080p      | 1080p → 720p → 540p     | 同上；与「最高可用」的区别只在语义（接口将来放开更高档时最高可用自动跟上） |
 * | 720p       | 720p → 540p → 480p      | 该档起向下各档 |
 * | 480p       | 480p → 360p             | 540p 在 480p 之上，不能排在 480p 后面当「降级」（那是升档）；360p 是未实测的最后兜底，只在 480p 请求失败时才试 |
 *
 * 注意这与模块的 `video_quality`（FilterPreferences，抖音内播放+下载
 * 画质，值 auto/max/1080/720/540）是**两件事**：保存画质单独持久化在
 * [DownloadSettings]（download_settings / save_quality），不写
 * video_quality，否则在首页选 480p 会顺带把抖音内播放也钉到 480p。
 */
enum class SaveQuality(val key: String, val label: String, val description: String) {
    AUTO("auto", "跟随抖音", "抖音给什么存什么"),
    MAX("max", "最高可用", "原画优先，文件最大"),
    P1080("1080", "1080p", "清晰，体积适中"),
    P720("720", "720p", "省流量，保存更快"),
    P480("480", "480p", "体积最小"),
    ;

    companion object {
        /** 默认最高可用 = 改版前固定 1080p 阶梯，升级不悄悄降画质。 */
        val DEFAULT = MAX

        fun fromKey(key: String?): SaveQuality =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

object VideoQuality {

    /**
     * 期望的清晰度档位，从高到低。下载时依次尝试，首个可用的即采用。
     * 这是「最高可用 / 1080p」的阶梯，也是改版前的固定阶梯，保持原值。
     */
    val LADDER = listOf("1080p", "720p", "540p")

    /** 对外展示的清晰度名称 */
    const val BEST_LABEL = "1080P"

    /** 某档保存画质的降级序列（ratio 值，高→低）。AUTO 为空 = 不改 ratio。 */
    fun ladderFor(quality: SaveQuality): List<String> = when (quality) {
        SaveQuality.AUTO -> emptyList()
        SaveQuality.MAX, SaveQuality.P1080 -> LADDER
        SaveQuality.P720 -> listOf("720p", "540p", "480p")
        // 540p 高于 480p，排在后面就不是降级而是升档，违背用户选小体积的意图；
        // 向下只剩 360p（未实测，仅作 480p 请求失败时的最后兜底）。
        SaveQuality.P480 -> listOf("480p", "360p")
    }

    /** 从抖音播放地址中取 video_id */
    fun extractVideoId(url: String): String? =
        Regex("video_id=([^&]+)").find(url)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

    /**
     * 只去水印、不动 ratio：「跟随抖音」档用。
     * - `playwm` → `play`（带水印改无水印）
     * - 删 `watermark=0/1` 参数（download_addr 那条 play 接口地址带它）
     */
    fun dewatermark(url: String): String {
        val noPath = url.replace("/playwm/", "/play/").replace("/playwm?", "/play?")
        val stripped = noPath
            .replace(Regex("[?&]watermark=[01](?=&|$)"), "")
            .replace("?&", "?")
            .replace(Regex("[?&]$"), "")
        // watermark 是第一个 query 参数时连 "?" 一起被删，剩下 "&video_id=x"：
        // 整串无 "?" 但还有 "&" 时把第一个 "&" 换回 "?"（与 ContentMapper 同款修复）。
        return if (stripped != noPath && !stripped.contains('?') && stripped.contains('&')) {
            stripped.replaceFirst("&", "?")
        } else {
            stripped
        }
    }

    /**
     * 规范化播放地址：去掉水印路径、把清晰度设为目标档。
     *
     * - `playwm` → `play`（带水印改无水印）
     * - `ratio=<任意>` → `ratio=<target>`；原地址没有该参数则追加
     *
     * 注意 ratio 的值可能带 `p` 后缀（`720p`），替换时必须整体替换，
     * 否则会拼出 `1080pp` 这种无效值。
     */
    fun rewrite(url: String, target: String): String {
        var u = dewatermark(url)
        u = if (Regex("[?&]ratio=[^&]*").containsMatchIn(u)) {
            u.replace(Regex("([?&])ratio=[^&]*"), "$1ratio=$target")
        } else {
            u + (if (u.contains("?")) "&" else "?") + "ratio=$target"
        }
        return u
    }

    /**
     * 由一条播放地址生成候选列表（高清在前），按 [LADDER] 降级。
     * 保留无参版本：旧调用与单测的语义（固定 1080 阶梯）不变。
     */
    fun candidates(url: String): List<String> {
        if (url.isEmpty()) return emptyList()
        return LADDER.map { rewrite(url, it) }.distinct()
    }

    /**
     * 按保存画质生成候选列表。AUTO 只给一条「原 ratio 去水印」；
     * 其余按 [ladderFor] 逐档生成，下载时依次尝试、失败降级。
     */
    fun candidates(url: String, quality: SaveQuality): List<String> {
        if (url.isEmpty()) return emptyList()
        val ladder = ladderFor(quality)
        if (ladder.isEmpty()) return listOf(dewatermark(url))
        return ladder.map { rewrite(url, it) }.distinct()
    }
}
