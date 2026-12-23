package com.knightlsy.douyin.ui

/**
 * 从一段任意文本里提取抖音 / TikTok 分享链接。
 *
 * 纯函数、顶层独立文件，理由同旧版：单测零依赖可覆盖。
 *
 * 覆盖面（审查 30）：旧白名单只认 v.douyin.com、www.douyin.com/video|note、
 * iesdouyin/share、vm.tiktok.com，漏了 m.douyin.com/share/*、无 www 的
 * douyin.com/video/*、www.douyin.com/share/*、tiktok.com/@user/video/* 等；
 * 且 fallback 泛 URL 会把其他站点的链接误吞进来，解析失败时还报「作品已删除」。
 * 现在按「已知域名（含任意子域名）」一刀切：域名对了才算链接，路径形态
 * 交给 VideoRepository.extractVideoId 判断；非抖音链接直接识别不出，
 * 上层报「不是抖音链接」，不再误吞。
 */
internal fun extractUrls(text: String): List<String> =
    douyinUrlPattern.findAll(text)
        .map { it.value.trimEnd(*trailingPunctuation) }
        .filter { it.length > "https://".length }
        .distinct()
        .toList()

/** 只取第一条（剪贴板自动识别等单链接场景）。多条识别走 [extractUrls]。 */
internal fun extractUrl(text: String): String? = extractUrls(text).firstOrNull()

// 已知域名（含任意子域名）+ 非空白路径。分享文案里链接后常粘着中文与标点，
// 路径字符集排除空白与中文，尾随标点在上面 trimEnd 掉。
private val douyinUrlPattern = Regex(
    """https?://(?:[a-zA-Z0-9-]+\.)*(?:douyin\.com|iesdouyin\.com|tiktok\.com)(?::\d+)?/[^\s<>"'，。；：！？、）】》\u4e00-\u9fff]*"""
)

private val trailingPunctuation = charArrayOf(
    '.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '"', '\'', '。', '，', '；', '：', '！', '？', '）', '】', '》',
)
