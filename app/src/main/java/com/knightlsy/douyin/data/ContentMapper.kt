package com.knightlsy.douyin.data

import android.util.Log

/**
 * DTO 到 [ContentInfo] 的映射，以及视频/图片地址的挑选逻辑。
 *
 * 这里每个函数都是纯函数：给定输入必得同一输出，不碰网络不碰磁盘。
 * pickBestImageUrl 曾经踩过 webp/jpeg 的坑（见注释），最该有测试。
 */

/** 沿用 VideoRepo 这个 tag，保持 `adb logcat -s VideoRepo` 的过滤习惯不变。 */
private const val TAG = "VideoRepo"

/**
 * @param quality 保存画质：决定视频候选地址的档位与降级序列。
 *   默认读 [DownloadSettings.currentSaveQuality]（用户在首页/设置页选的档，
 *   MainViewModel 构造 DownloadSettings 时已刷新快照）；单测可显式传入。
 */
internal fun ItemObj.toContentInfo(
    quality: SaveQuality = DownloadSettings.currentSaveQuality,
): ContentInfo? {
    // Gson 显式 null 会绕过 DTO 的非空声明（见 DouyinModels 注释）：
    // 这里所有 String/List 都按可空消费，字段被风控剥空时降级不整单失败。
    val authorName = this.author?.nickname?.takeIf { it.isNotEmpty() } ?: "未知"
    // sec_uid 同样可能被 Gson 塞 null / 风控剥空，按可空消费，拿不到留空
    val authorSecUid = this.author?.sec_uid.orEmpty()
    val title = this.desc.orEmpty().ifEmpty { "未命名" }
    val awemeId = this.aweme_id.orEmpty()

    // url_list 本身或元素都可能是 null，挑第一个非空地址而不是盲取 [0]
    val videoUrl = this.video?.play_addr?.url_list?.firstOrNull { !it.isNullOrEmpty() }
        ?: this.video?.download_addr?.url_list?.firstOrNull { !it.isNullOrEmpty() }
    val cover = this.video?.cover?.url_list?.firstOrNull { !it.isNullOrEmpty() } ?: ""
    val duration = this.video?.duration ?: 0

    if (!this.images.isNullOrEmpty()) {
        // 每张图挑最优地址。
        //
        // 背景（2026-10 实测，slidesinfo 接口）：
        //   url_list          → 2160x2880，tplv-dy-aweme-images:q75  【无水印】
        //   download_url_list → 2160x2880，tplv-dy-water-v2          【带水印】
        //   分享页接口只给 1440x1920 —— 这就是改走 slidesinfo 的原因。
        //
        // 所以优先 url_list（同分辨率且无水印），只有它为空才退回 download_url_list。
        // jpeg 优先于 webp：同分辨率下码率约 2.3 倍，暗部/细纹理更好；
        // 且 Motion Photo 合成只接受 jpg 主图，webp 会让合成被跳过退化成静图。
        //
        // 一次遍历同时产出 imageUrls 与 animatedUrls：取不到静态图地址的那一项
        // 两个列表都跳过，保证下标严格一一对应（见 [ContentInfo.ImageCollection.animatedUrls]）。
        // 曾经 imageUrls 用 mapNotNull+filter 丢项、animatedUrls 却全量 map，
        // 某张图被风控剥空时两个列表长度不一致，实况视频会错位挂到别的静图上。
        val imageUrls = mutableListOf<String>()
        val animatedUrls = mutableListOf<String?>()
        val imageCandidateUrls = mutableListOf<List<String>>()
        for (img in this.images.filterNotNull()) {
            // 镜像候选（批次1 图集治理）：watermark_free 原图链优先，其次
            // url_list；download_url_list 带水印，只在前两者都空时才兜底，
            // 不混进镜像列表（否则首选失败会静默存下水印图）。
            // heic/avif 的 jpeg 变体由 orderImageCandidates 插到原地址前。
            val primary = DownloadGovernance.orderImageCandidates(
                ((img.watermark_free_download_url_list ?: emptyList()) + (img.url_list ?: emptyList()))
            )
            val candidates = primary.ifEmpty {
                DownloadGovernance.orderImageCandidates(img.download_url_list)
            }
            val best = candidates.firstOrNull()
            if (best.isNullOrEmpty()) continue // 这张图没有可用地址：静态图和实况视频两边都跳过
            imageUrls.add(best)
            imageCandidateUrls.add(candidates)
            animatedUrls.add(img.video?.let { pickLiveVideoUrl(it) })
        }
        if (imageUrls.isNotEmpty()) {
            // 实况图(Live Photo): images[i].video 存在时该图有动态视频版本。
            //
            // ★ 必须优先 play_addr，它才无水印。2026-10 实测同一条实况（slidessinfo）：
            //   play_addr     -> 337508 B, 720x960, 3.0s/90帧   【无水印】raw 原片
            //   download_addr -> 640306 B, 720x960, 6.0s/180帧  【带水印】
            //                    水印 = 抖音logo + 「抖音号: xxx」+ 搜索图标，固定在左上角
            //                    且 6s 版是 3s 动作重复两遍，每帧都有水印
            // download_addr 的 official play 接口 URL 里明确带 `watermark=1`：
            //   .../aweme/v1/play/?video_id=xxx&ratio=720p&watermark=1&media_type=2
            // 把该参数去掉就回到 337508 B 的无水印版 —— 但既然 play_addr 直接给了
            // 无水印地址，就没有必要自己拼参数（拼参数还依赖 video_id，易随接口变动失效）。
            // download_addr 仅作兜底：play_addr 为空时才用，用前尽量去掉 watermark 参数。
            val liveCount = animatedUrls.count { it != null }
            if (liveCount > 0) Log.d(TAG, "ImageCollection: ${imageUrls.size} images, live=$liveCount (play_addr/无水印优先)")
            return ContentInfo.ImageCollection(awemeId, title, authorName, imageUrls.first(), imageUrls, this.create_time, animatedUrls,
                authorSecUid = authorSecUid, imageCandidateUrls = imageCandidateUrls)
        }
    }

    // 视频候选治理（批次1）：play_addr 全部镜像先过治理（排除明确水印/音轨、
    // 嫌疑转码流降尾），首选生成 ratio 阶梯，其余镜像 + bit_rate 档位 +
    // 可去水印的 download_addr 作兜底（阶梯失败/轨校验不合格时换候选）。
    val governedPlay = DownloadGovernance.governVideoUrls(this.video?.play_addr?.url_list)
    val bitRateFallbacks = bitRateCandidateUrls(this.video)
    val downloadFallbacks = downloadAddrCandidateUrls(this.video)
    val primaryVideoUrl = governedPlay.firstOrNull()
        ?: bitRateFallbacks.firstOrNull()
        ?: downloadFallbacks.firstOrNull()
        // sole-source 兜底：只有 download_addr 直链时保留旧行为（未验证其
        // 是否烧录水印，不误杀）；明确音轨地址不兜底，存下来必是坏文件。
        ?: videoUrl?.takeUnless { DownloadGovernance.isAudioTrackUrl(it) }
    if (!primaryVideoUrl.isNullOrEmpty()) {
        Log.d(TAG, "Video: ${primaryVideoUrl.take(80)}")
        // 清晰度由 URL 的 ratio 参数决定，web 接口最高 1080p（实测 1440p/2160p
        // 返回的是同一个 1080p 文件）。候选按用户选的保存画质生成并逐档降级
        // （跟随抖音 = 不改 ratio 只去水印，见 VideoQuality.ladderFor）。
        val candidates = VideoQuality.candidates(primaryVideoUrl, quality)
            .ifEmpty { listOf(VideoQuality.dewatermark(primaryVideoUrl)) }
        val fallbacks = DownloadGovernance.governVideoUrls(
            (governedPlay.drop(1) + bitRateFallbacks + downloadFallbacks)
                .map { VideoQuality.dewatermark(it) }
        ).filterNot { it in candidates }
        val best = candidates.first()
        Log.d(TAG, "保存画质 ${quality.label}(${quality.key}): 候选 ${candidates.size} 档")
        return ContentInfo.Video(awemeId, title, authorName, cover, best, duration, this.create_time,
            diggCount = this.statistics?.digg_count ?: 0,
            commentCount = this.statistics?.comment_count ?: 0,
            shareCount = this.statistics?.share_count ?: 0,
            width = this.video?.width ?: 0,
            height = this.video?.height ?: 0,
            candidateUrls = candidates,
            authorSecUid = authorSecUid,
            fallbackUrls = fallbacks
        )
    }

    return null
}

/**
 * 挑实况视频(MP4)的下载地址 —— 目标是**无水印**。
 *
 * 2026-10 实测同一条实况（slidesinfo 的 images[i].video）：
 *
 * | 来源           | 大小     | 时长/帧数    | 水印           |
 * |----------------|----------|--------------|----------------|
 * | `play_addr`    | 337508 B | 3.0s / 90f   | 无（原片）      |
 * | `download_addr`| 640306 B | 6.0s / 180f  | 有（每帧左上角） |
 *
 * `download_addr` 那条 `douyin.com/aweme/v1/play/` 地址显式带 `watermark=1`，
 * 返回的 MP4 左上角有「抖音 logo + 抖音号: xxx + 搜索图标」，而且时长翻倍
 * （同一段 3s 素材放两遍）。把 `watermark=1` 参数删掉就回到 337508 B 的无水印原片；
 * 但 `douyinvod.com` 那条路径本身带水印，删参数无效，所以只对 play 接口生效。
 *
 * 因此顺序是：play_addr[0] → download_addr 里能去水印的那条 → download_addr[0] 兜底。
 */
internal fun pickLiveVideoUrl(v: ImageVideoObj): String? {
    v.play_addr?.url_list?.firstOrNull { !it.isNullOrEmpty() }?.let { return it }
    val dl = v.download_addr?.url_list?.filterNotNull()?.filter { it.isNotEmpty() }.orEmpty()
    dl.firstOrNull { it.contains("/aweme/v1/play/") }?.let { return stripWatermarkParam(it) }
    return dl.firstOrNull()
}

// 清晰度与水印处理已统一收敛到 VideoQuality（见 VideoQuality.kt）。
// 原先的 cleanUrl 正则不含 p 后缀，会把 ratio=1440p 改成 ratio=1080pp，故移除。

/**
 * 去掉抖音播放地址里的水印开关参数。
 *
 * `download_addr` 那条 `www.douyin.com/aweme/v1/play/` 地址带 `watermark=1`，
 * 拿到的 MP4 左上角会有「抖音logo + 抖音号: xxx」水印，且时长被拉长到两倍
 * （同段 3s 素材重复两遍）。实测把 `watermark=1` 删掉即回到无水印原片：
 *   watermark=1  -> 640306 B  带水印
 *   （删除）      -> 337508 B  无水印
 *
 * 只在 play_addr 没有地址、退回 download_addr 兜底时才需要调用。
 */
internal fun stripWatermarkParam(url: String): String {
    val stripped = url.replace(Regex("[?&]watermark=1(?=&|$)"), "").replace(Regex("[?&]watermark=0(?=&|$)"), "")
    // 去掉参数后可能出现 "?&" 或末尾多余的 "?"/"&"
    var u = stripped.replace("?&", "?").replace(Regex("[?&]$"), "")
    // 回归修复：watermark 是 query 的第一个参数时，上面的正则连 "?" 一起删掉，
    // 剩下 "&video_id=x" 这种残缺 query。此时若整串已无 "?" 但还有 "&"，
    // 把第一个 "&" 换回 "?" 即可恢复合法 URL。
    // 只在确实删过 watermark 参数（stripped 变短）时才修：没动过的 URL 必须原样返回。
    if (stripped != url && !u.contains('?') && u.contains('&')) {
        u = u.replaceFirst("&", "?")
    }
    return u
}

/**
 * 从同图的多个候选 URL 中挑最合适的。
 *
 * 抖音 images[i].url_list 里的条目是**同一张图的不同编码/尺寸**, 顺序不固定:
 * 典型为 [webp, webp, jpeg]。排序是**格式优先于像素**（审查 D5）：
 * jpeg（码率更高、且 Motion Photo 合成只接受 jpg 主图，选了 webp 实况
 * 直接退化成静图）> png（无损）> 无扩展名直链 > webp > heic/avif
 * （相册兼容性最差，只作兜底）；**同格式**再按 URL 里能解析出的像素数
 * （`2160x2880`、`w=2160&h=2880`、`~tplv-...:q75` 质量分）比大小。
 * 代价是低清 jpeg 会压过高清 webp —— 这是刻意的：实况合成需要 jpeg，
 * 且同图候选的尺寸档通常一致，像素差多半只是编码模板标记不同。
 */
internal fun pickBestImageUrl(urls: List<String>?): String? =
    DownloadGovernance.orderImageCandidates(urls).firstOrNull()

/**
 * bit_rate 档位兜底候选（批次1）：分享页 bit_rate 多为 null，slidesinfo/
 * 其它接口给得出时才有值。排序：可兼容编码（H.264>HEVC）按高度从高到低，
 * ByteVC1 整体排最后——最高档只有 ByteVC1 时先退一档用兼容编码，
 * 避免相册黑屏；全是 ByteVC1 时仍保留（抖音内可播，好过直接失败）。
 * 高度解析不出来且宽高都为 0 的条目疑似 DASH 音轨，只在有明确视频
 * 档位时排除；全部都解析不出高度时不误杀，交给下载后轨道校验。
 */
internal fun bitRateCandidateUrls(video: VideoObj?): List<String> {
    val gears = video?.bit_rate?.filterNotNull().orEmpty()
    if (gears.isEmpty()) return emptyList()
    data class Gear(val height: Int, val codecRank: Int, val urls: List<String>)
    val parsed = gears.map { gear ->
        val height = maxOf(
            gear.play_addr?.height ?: 0,
            DownloadGovernance.heightFromGearName(gear.gear_name)
        )
        // 分编码地址各自带编码标记：play_addr_265 是 HEVC、bytevc1 是私有编码，
        // 与主 play_addr 分开计 rank，同档内 H.264 先行。
        val entries = listOf(
            DownloadGovernance.codecRank(gear.is_h265 != 0, gear.is_bytevc1 != 0) to
                DownloadGovernance.governVideoUrls(gear.play_addr?.url_list),
            2 to DownloadGovernance.governVideoUrls(gear.play_addr_265?.url_list),
            3 to DownloadGovernance.governVideoUrls(gear.play_addr_bytevc1?.url_list),
        ).filter { it.second.isNotEmpty() }
        entries.map { (rank, urls) -> Gear(height, rank, urls) }
    }.flatten().filter { it.urls.isNotEmpty() }
    if (parsed.isEmpty()) return emptyList()
    val hasKnownVideo = parsed.any { it.height > 0 }
    val usable = if (hasKnownVideo) parsed.filter { it.height > 0 } else parsed
    val sorted = usable.sortedWith(
        compareBy<Gear> { if (it.codecRank >= 3) 1 else 0 }
            .thenByDescending { it.height }
            .thenBy { it.codecRank }
    )
    return DownloadGovernance.governVideoUrls(sorted.flatMap { it.urls })
}

/**
 * download_addr 兜底候选：只认能去水印的形态（play 接口地址删 watermark
 * 参数、playwm 改 play），其余形态（如 douyinvod 直链，实况图实测烧录
 * 水印且删参数无效）只在没有任何其它来源时由调用方 sole-source 兜底，
 * 这里不收，避免有无水印候选时还混进水印流。
 */
internal fun downloadAddrCandidateUrls(video: VideoObj?): List<String> {
    val dl = video?.download_addr?.url_list?.filterNotNull()
        ?.filter { it.isNotEmpty() }.orEmpty()
    val transformable = dl.filter {
        it.contains("/aweme/v1/play/") || it.contains("/playwm/") || it.contains("/playwm?")
    }.map { VideoQuality.dewatermark(it) }
    return DownloadGovernance.governVideoUrls(transformable)
}
