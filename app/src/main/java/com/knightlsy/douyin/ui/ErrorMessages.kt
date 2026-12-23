package com.knightlsy.douyin.ui

/**
 * 主页错误的类型。错误条的「重试」按类型分发，不能一律重新解析：
 * 粘贴时没链接该重新读剪贴板，分享没链接/没权限重试解析毫无意义。
 */
enum class MainErrorKind {
    /** 解析请求失败（网络/超时/拿不到作品信息）：可按原链接重试。 */
    PARSE_FAILED,

    /** 链接本身识别不出作品，或输入为空：改链接，而不是重试同一条。 */
    INVALID_LINK,

    /** 解析开始前就判定无网络：恢复网络后可按原链接重试。 */
    NO_NETWORK,

    /** 点「粘贴并解析」时剪贴板里没有链接：重试 = 重新读剪贴板。 */
    PASTE_NO_LINK,

    /** 分享进来的文本里没有链接：没有可重试的动作，只能关闭。 */
    SHARE_NO_LINK,

    /** 存储权限被拒：要去系统设置，应用内没有可重试的动作。 */
    PERMISSION,
}

/**
 * 一条主页错误：人话 + 类型 +（可选）诊断原文 +（可选）重试要用的原链接。
 *
 * [diagnostic] 只放现有结构里已有的东西（ParseDiag 的环节日志、异常 message），
 * 由错误条上的「复制诊断」按钮按需复制 —— 不再拼进 [message] 里截断展示，
 * 也不在失败时静默覆盖用户剪贴板里的分享链接。
 *
 * [retryUrl] 是解析时的链接快照：用户事后改了输入框，重试仍针对出错的那条。
 */
data class MainError(
    val kind: MainErrorKind,
    val message: String,
    val diagnostic: String? = null,
    val retryUrl: String? = null,
)

/**
 * 把技术异常翻译成人话。
 *
 * 之前是 `error = "解析失败: ${e.message}"`，直接把异常原文甩给用户 ——
 * 视频被作者删掉、设成私密、或者链接过期时，用户看到的是
 * 「HTTP响应状态异常」「HTTP 403」这种，既不知道发生了什么，也不知道要不要重试。
 *
 * 这里只翻译能确定的几种（超时/DNS = 网络侧），
 * 其余统一收敛成一句「稍后重试」，不再暴露原始异常文本 ——
 * 原文通过 MainError.diagnostic 进「复制诊断」，排查能力不受影响。
 *
 * 403/404/410 不再断言「已被作者删除」：限流、WAF、链接过期都会返回同样的码，
 * 断言错了用户会放弃一条其实还能下的作品；图集也走这条路，所以说「作品」不说「视频」。
 *
 * 为什么放在这里（顶层、独立文件）：
 * - 纯字符串映射，不依赖任何类状态，却困在 MainViewModel（God ViewModel）里，
 *   单测它得先构造整个 ViewModel。搬成顶层 internal fun 后可直接被单测覆盖。
 * - 放在 ui 包：它的产出就是给用户看的文案，属于 UI 层职责。
 */
internal fun humanizeParseError(raw: String?): String {
    if (raw.isNullOrBlank()) return "解析失败，请稍后重试"
    val m = raw.lowercase()
    return when {
        // 403/404/410：内容没了、链接失效、被限流都可能，文案留余地
        m.contains("403") || m.contains("404") || m.contains("410") ->
            "作品可能已被删除或设为私密，也可能是链接失效或访问受限，稍后重试看看"
        m.contains("http") && (m.contains("状态") || m.contains("status") || m.contains("code")) ->
            "作品可能已被删除或设为私密，也可能是链接失效或访问受限，稍后重试看看"
        m.contains("timeout") || m.contains("timed out") || m.contains("超时") ->
            "请求超时，请检查网络后重试"
        m.contains("unable to resolve host") || m.contains("unknownhost") || m.contains("dns") ->
            "网络不可用，请检查网络连接"
        m.contains("connect") || m.contains("socket") || m.contains("network") ->
            "网络连接失败，请检查网络后重试"
        else -> "解析失败，请稍后重试"
    }
}
