package com.knightlsy.douyin.data

/**
 * 下载候选治理（批次1，2027-01-03 同类项目参考第 1/2 项的自研实现）。
 *
 * 原则 fail-closed 但不误杀：
 * - 明确水印流（playwm 路径、watermark=1 参数）与明确音轨地址（/audio/ 等）
 *   直接排除，宁可换候选/失败也不存坏文件；
 * - 未经样本验证的嫌疑标记（c000-ce 转码流说法）只降到队尾，不排除——
 *   说法若不成立，正常流仍能下；成立时也只在无其它候选时才轮到它，
 *   且落盘前还有轨道校验兜底；
 * - playwm→play 的去水印改写保留：本仓 2026-10 实测 play 路径返回无水印
 *   原片（见 VideoQuality/ContentMapper 注释），外部「已失效」说法无样本
 *   可验，不据此放弃改写；改写后的地址不再带明确水印标记，按正常流处理，
 *   下载失败则走其它候选，不回退到带水印原地址。
 */
internal object DownloadGovernance {

    /** 路径段 playwm 或 watermark=1：服务端明确下发的带水印流。 */
    fun isExplicitWatermarkUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore('?')
        if (path.contains("/playwm/") || path.endsWith("/playwm")) return true
        return Regex("[?&]watermark=1(?=&|$)").containsMatchIn(lower)
    }

    /** DASH 音轨地址的明确标记（与模块侧 looksLikeAudioUrl 同口径）。 */
    fun isAudioTrackUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore('?')
        return lower.contains("/audio/") ||
            lower.contains("media-audio") ||
            lower.contains("mime_type=audio") ||
            lower.contains("mime_type=audio%2f") ||
            path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".aac")
    }

    /**
     * 疑似转码水印流标记（c000-ce）。无 41.6/41.7 样本验证，只降序不排除。
     * 匹配独立段，避免误伤文件名里偶然含子串的正常地址：
     * 段边界为 / - _ . ~ : 或串首尾。
     */
    fun isSuspectTranscodeUrl(url: String): Boolean =
        Regex("(^|[/\\-_~.:])c000-ce([/\\-_~.:?]|$)").containsMatchIn(url.lowercase())

    /**
     * 视频候选治理：去空、去重、排除明确水印/音轨、嫌疑流降到队尾。
     * 保持其余相对顺序（调用方已按来源/编码排好序）。
     */
    fun governVideoUrls(urls: List<String?>?): List<String> {
        val usable = urls?.filterNotNull()?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.filterNot { isExplicitWatermarkUrl(it) || isAudioTrackUrl(it) }
            ?.distinct()
            .orEmpty()
        // stable partition：嫌疑流整体后移，组内顺序不变
        return usable.filterNot { isSuspectTranscodeUrl(it) } +
            usable.filter { isSuspectTranscodeUrl(it) }
    }

    /**
     * HEIC/HEIF/AVIF 地址的 jpeg 变体：只改路径扩展名，query 原样保留。
     * 抖音 .heic 可能是 VVC/H.266 容器、相册与系统解码都打不开；CDN 若按
     * 扩展名做格式转换，变体能拿到 jpeg。变体是否成立不预设——它只是排在
     * 原地址之前的额外候选，落盘前有魔数+解码校验，拿不到/解不开自动
     * 回到原地址，不会存坏图。非 heic/heif/avif 返回 null。
     */
    fun jpegVariantUrl(url: String): String? {
        val q = url.indexOf('?')
        val path = if (q >= 0) url.substring(0, q) else url
        val query = if (q >= 0) url.substring(q) else ""
        val lower = path.lowercase()
        for (ext in listOf(".heic", ".heif", ".avif")) {
            if (lower.endsWith(ext)) {
                return path.dropLast(ext.length) + ".jpeg" + query
            }
        }
        return null
    }

    /**
     * 图片镜像候选排序：jpeg 变体插到对应 heic/avif 原地址之前，
     * 其余按格式优先（jpeg>png>无扩展名>webp>heic/avif）、同格式比像素。
     * 与 pickBestImageUrl 同口径，首选即旧行为的最优地址。
     */
    fun orderImageCandidates(urls: List<String?>?): List<String> {
        val usable = urls?.filterNotNull()?.filter { it.isNotEmpty() }
            ?.distinct().orEmpty()
        if (usable.isEmpty()) return emptyList()
        // 先展开 jpeg 变体再统一排序：变体与原图同分辨率，按 jpeg 格式
        // 排名应排到 webp/heic 之前，而不是贴在原地址旁边。
        val expanded = mutableListOf<String>()
        for (u in usable) {
            jpegVariantUrl(u)?.let { variant ->
                if (variant !in expanded && variant !in usable) expanded.add(variant)
            }
            if (u !in expanded) expanded.add(u)
        }
        return expanded.sortedWith(
            compareByDescending<String> { imageFormatRank(it) }
                .thenByDescending { imagePixelScore(it) }
        )
    }

    fun imageFormatRank(url: String): Int {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".jpeg") || path.endsWith(".jpg") -> 4
            path.endsWith(".png") -> 3
            path.endsWith(".webp") -> 1
            path.endsWith(".heic") || path.endsWith(".heif") || path.endsWith(".avif") -> 0
            else -> 2 // 无扩展名（接口直链）不劣于 webp，保持旧回退语义
        }
    }

    /** 像素数：显式宽高优先；只有质量分 qNN 时乘小系数做同量级参考。 */
    fun imagePixelScore(url: String): Long {
        val lower = url.lowercase()
        Regex("""(\d{3,5})x(\d{3,5})""").find(lower)?.let {
            val w = it.groupValues[1].toLongOrNull() ?: 0L
            val h = it.groupValues[2].toLongOrNull() ?: 0L
            if (w > 0 && h > 0) return w * h
        }
        val w = Regex("""[?&](?:w|width)=(\d{3,5})""").find(lower)?.groupValues?.get(1)?.toLongOrNull()
        val h = Regex("""[?&](?:h|height)=(\d{3,5})""").find(lower)?.groupValues?.get(1)?.toLongOrNull()
        if (w != null && h != null && w > 0 && h > 0) return w * h
        val q = Regex(""":q(\d{1,3})(?:\b|[^0-9])""").find(lower)?.groupValues?.get(1)?.toLongOrNull()
        return if (q != null) q * 1_000L else 0L
    }

    /** 编码兼容序：H.264 最兼容，HEVC 次之，ByteVC1（私有编码）最后。 */
    fun codecRank(isH265: Boolean, isByteVc1: Boolean): Int = when {
        isByteVc1 -> 3
        isH265 -> 2
        else -> 0
    }

    /** gear_name 形如 normal_1080_0 / adapt_lower_540_1，取首个合理高度段。 */
    fun heightFromGearName(gearName: String?): Int {
        if (gearName.isNullOrEmpty()) return 0
        for (part in gearName.split(Regex("[^0-9]+"))) {
            val value = part.toIntOrNull() ?: continue
            if (value in 144..4320) return value
        }
        return 0
    }
}
