package com.knightlsy.douyin.data

/**
 * 下载失败原因分类（任务卡 / 失败通知 / 重试策略共用一份）。
 *
 * 此前只有一句人话文案，链接过期、断网、画质不可用混在一起，
 * 用户不知道该等网络、换画质还是重新复制链接；重试也一律拿
 * 解析时的旧下载地址再下，地址已过期时必然再失败一次。
 *
 * 分类只认能确定的信号，其余归 [UNKNOWN]，不编造原因：
 * - 403/404/410 可能是地址过期、限流或作品已删，归「链接可能过期」，
 *   重试时先按原分享链接重新解析拿新地址，文案留余地不断言已删；
 * - 上游已经写好的人话（仅 WiFi / 空间 / 权限）原样透传为 message，
 *   只补一个分类标签，不改处置办法。
 */
enum class DownloadFailureKind(val label: String) {
    /** 下载地址过期/被限流：重试先重新解析原链接。 */
    LINK_EXPIRED("链接可能过期"),
    /** 断网/超时/服务器暂时不可用：恢复后直接重试。 */
    NETWORK("网络问题"),
    /** 所选画质/音轨/封面不可用：重试自动降档，仍不行换档位。 */
    QUALITY_UNAVAILABLE("画质不可用"),
    /** 作品已删除/私密/不存在：重试多半无用，先确认作品还在。 */
    WORK_UNAVAILABLE("作品不可用"),
    STORAGE("存储空间不足"),
    PERMISSION("没有存储权限"),
    /** 仅 WiFi 策略拦截：连 WiFi 或改设置后重试。 */
    POLICY("移动网络受限"),
    /** 图集部分成功：重试只补失败的那几张。 */
    PARTIAL("部分完成"),
    UNKNOWN("下载失败"),
}

data class DownloadFailure(
    val kind: DownloadFailureKind,
    /** 给用户看的一句处置建议（不含分类标签，界面单独展示标签）。 */
    val message: String,
) {
    /** 重试前是否值得先按原分享链接重新解析拿新地址。 */
    val shouldReparse: Boolean
        get() = kind == DownloadFailureKind.LINK_EXPIRED ||
            kind == DownloadFailureKind.QUALITY_UNAVAILABLE
}

/** 把下载层/上游的原始错误分类。纯字符串判定，单测覆盖。 */
internal fun classifyDownloadFailure(raw: String?): DownloadFailure {
    if (raw.isNullOrBlank()) {
        return DownloadFailure(DownloadFailureKind.UNKNOWN, "下载失败，可重试一次")
    }
    val m = raw.lowercase()
    return when {
        // 部分完成说明（「成功 X 张，失败 Y 张」）原文就是处置信息
        "成功" in raw && "失败" in raw && "张" in raw ->
            DownloadFailure(DownloadFailureKind.PARTIAL, raw)
        "仅 wifi" in m || "仅wifi" in m ->
            DownloadFailure(DownloadFailureKind.POLICY, raw)
        "存储空间不足" in raw || "space" in m || "enospc" in m ->
            DownloadFailure(
                DownloadFailureKind.STORAGE,
                if (raw.any { it in '一'..'鿿' }) raw else "存储空间不足，清理后重试",
            )
        "存储权限" in raw || "permission" in m || "eacces" in m ->
            DownloadFailure(
                DownloadFailureKind.PERMISSION,
                if (raw.any { it in '一'..'鿿' }) raw
                else "没有存储权限，文件无法保存到相册。请在系统设置里允许「存储」权限后重试",
            )
        // 作品明确不存在才归这一类；裸 404 仍可能是地址失效，见下
        "已删除" in raw || "设为私密" in raw || "not_exist" in m ||
            "作品不存在" in raw || "内容不存在" in raw ->
            DownloadFailure(
                DownloadFailureKind.WORK_UNAVAILABLE,
                "作品可能已被删除或设为私密。先在抖音里确认作品还在，再重试",
            )
        // 画质/音轨/封面这类「这个档位没有」：下载层已自动降档，
        // 全档失败才到这里，重新解析拿新候选链再试
        "画质" in raw || "清晰度" in raw || "没有音轨" in raw ||
            "音频提取失败" in raw || "没有封面" in raw ||
            "无可用播放地址" in raw || "没有可用" in raw ->
            DownloadFailure(
                DownloadFailureKind.QUALITY_UNAVAILABLE,
                "这个画质暂时下不了。重试会自动换档位，仍失败可在预览里换一档再下",
            )
        "403" in raw || "404" in raw || "410" in raw ||
            "地址已失效" in raw || "链接失效" in raw || "链接过期" in raw ||
            "风控" in raw || "不是有效的 mp4" in m || "不是有效的mp4" in m ->
            DownloadFailure(
                DownloadFailureKind.LINK_EXPIRED,
                "下载地址可能已失效。点重试会先重新解析链接再下；仍失败可能是作品已删除、设为私密或访问受限",
            )
        "timeout" in m || "timed out" in m || "超时" in raw ->
            DownloadFailure(DownloadFailureKind.NETWORK, "请求超时，检查网络后重试")
        "unable to resolve host" in m || "unknownhost" in m || "dns" in m ||
            "network" in m || "connect" in m || "socket" in m ||
            "网络" in raw || "http 5" in m || "服务器" in raw ->
            DownloadFailure(
                DownloadFailureKind.NETWORK,
                if ("当前没有网络" in raw) raw else "网络连接失败，检查 WiFi 或流量后重试",
            )
        // 其余中文人话原文透传（处置办法就在原文里），只补未知标签
        raw.any { it in '一'..'鿿' } ->
            DownloadFailure(DownloadFailureKind.UNKNOWN, raw)
        else ->
            DownloadFailure(DownloadFailureKind.UNKNOWN, "下载失败，可重试一次")
    }
}
