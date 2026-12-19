package com.knightlsy.douyin.data

/**
 * 一条 GitHub Release 的精简信息。
 *
 * [draft] / [prerelease] / [hasApk] 由调用方从接口原样填进来，
 * 「能不能进更新日志」统一交给 [ReleaseNotes.isUsable] 判断，
 * 免得两个调用点各写一套过滤条件后慢慢漂移。
 */
data class ReleaseEntry(
    val tagName: String,
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    /** 这条 release 有没有带 .apk 资源。没有包的版本用户装不了，不该出现在日志里。 */
    val hasApk: Boolean = true,
    val publishedAt: String = "",
    val downloadUrl: String = "",
)

/** 合并后的更新日志。[versionCount] 是真正写进 [text] 的版本条数。 */
data class MergedNotes(
    val text: String,
    val versionCount: Int,
    val truncated: Boolean,
)

/**
 * 更新日志的纯逻辑：版本号比较、版本区间筛选、markdown 清理、合并与截断。
 *
 * 为什么单独抽一个文件：
 *   - 强制更新弹窗（UpdateChecker）和关于页（AboutScreen）都要用同一套规则，
 *     两处各写一份，跨版本时显示的区间迟早不一致；
 *   - 这里不碰 Android 也不碰网络，可以直接跑 JVM 单测。
 */
object ReleaseNotes {

    /** 合并后的总长度上限。跨十几个版本时不能把界面撑爆。 */
    const val MAX_LENGTH = 4000

    /** 截断时追加在末尾的提示。 */
    const val TRUNCATE_HINT = "…更早版本的更新内容已省略"

    /** 版本小标题前缀，全 App 统一用这一种写法。 */
    private const val VERSION_TITLE_PREFIX = "【"
    private const val VERSION_TITLE_SUFFIX = "】"

    /** 小节标题（### 修复 / ### 新增）统一渲染成这个前缀，全 App 只有这一种。 */
    private const val SECTION_PREFIX = "▍"

    /** 放不下整块时，至少要剩这么多字符才值得塞半截，否则直接收尾。 */
    private const val MIN_PARTIAL_CHARS = 40

    /** `## v1.15.7` / `## 1.15.7` 这种版本标题行。 */
    private val VERSION_HEADING =
        Regex("""^\s{0,3}#{1,6}\s*[vV]?(\d+(?:\.\d+)*)\s*$""")

    /** 其余 `#` 标题行。 */
    private val SUB_HEADING = Regex("""^\s{0,3}#{1,6}\s+(.+)$""")

    /** markdown 的无序列表记号，统一换成「·」。 */
    private val LIST_MARKER = Regex("""^\s*[-*+]\s+""")

    private val BLOCKQUOTE = Regex("""^\s*>\s?""")

    /** 正文顶部那行「更新内容：」，每个版本的 body 里都有，合并后纯属噪音。 */
    private val NOISE_LINE = Regex("""^\s*更新内容[:：]?\s*$""")

    private val HTML_COMMENT = Regex("""(?s)<!--.*?-->""")

    private val IMAGE_INLINE = Regex("""!\[([^\]]*)]\([^)]*\)""")
    private val LINK_INLINE = Regex("""\[([^\]]+)]\([^)]*\)""")

    /** `**加粗**` / `__加粗__` / `*斜体*` / `_斜体_`，只去记号，保留文字。 */
    private val EMPHASIS = Regex("""(\*\*|__|\*|_)(?=\S)(.*?)(?<=\S)\1""")

    // ---------------------------------------------------------------- 版本号

    /** 去掉 tag 上的 v 前缀和空白。 */
    fun normalizeVersion(tag: String): String = tag.trim().removePrefix("v").removePrefix("V")

    /**
     * 语义化版本数值比较：逐段比较主/次/修订号，缺段按 0 处理。
     *
     * 与 [UpdateChecker] 原有的实现是同一套（那段是跟着「过滤 prerelease」一起写的），
     * 现在收敛到这里，两处调用同一个函数，避免出现「强制更新认为是新版、关于页认为是旧版」。
     * 字符串比较会把 1.15.10 判成比 1.15.9 小，所以必须逐段转数字。
     */
    fun compareVersions(a: String, b: String): Int {
        val left = a.split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val right = b.split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrElse(i) { 0 }
            val r = right.getOrElse(i) { 0 }
            if (l != r) return l - r
        }
        return 0
    }

    /**
     * 这条 release 能不能进更新日志：
     * 草稿、预发布（接口标记或 tag 里带 `-`）、没有 apk 包的、版本号空的，一律跳过。
     */
    fun isUsable(entry: ReleaseEntry): Boolean {
        if (entry.draft || entry.prerelease || !entry.hasApk) return false
        val v = normalizeVersion(entry.tagName)
        return v.isNotEmpty() && !v.contains('-')
    }

    /** 可用条目里版本号最大的那条；没有可用条目返回 null。 */
    fun latestEntry(entries: List<ReleaseEntry>): ReleaseEntry? =
        entries.filter { isUsable(it) }.maxWithOrNull(
            Comparator { a, b ->
                compareVersions(normalizeVersion(a.tagName), normalizeVersion(b.tagName))
            }
        )

    /**
     * 选出要显示的版本区间，规则：
     *
     *   - 当前已是最新（latest <= current）：只保留当前版本这一条；
     *   - 跨版本（current < latest）：保留 (current, latest] 区间内的全部版本，
     *     按版本号从新到旧排；
     *   - 比当前版本还旧的一律不要 —— 用户已经装过了，再列出来只是噪音。
     *
     * 版本比较一律走 [compareVersions] 的数值比较，不做字符串比较。
     */
    fun selectRange(
        entries: List<ReleaseEntry>,
        current: String,
        latest: String,
    ): List<ReleaseEntry> {
        val cur = normalizeVersion(current)
        val lat = normalizeVersion(latest)
        if (cur.isEmpty() || lat.isEmpty()) return emptyList()

        val usable = entries.filter { isUsable(it) }
        val picked = if (compareVersions(lat, cur) <= 0) {
            usable.filter { normalizeVersion(it.tagName) == cur }
        } else {
            usable.filter {
                val v = normalizeVersion(it.tagName)
                compareVersions(v, cur) > 0 && compareVersions(v, lat) <= 0
            }
        }

        return picked
            .distinctBy { normalizeVersion(it.tagName) }
            .sortedWith(
                Comparator { a, b ->
                    compareVersions(normalizeVersion(b.tagName), normalizeVersion(a.tagName))
                }
            )
    }

    // ---------------------------------------------------------------- 正文

    /**
     * 从一条 release 的 body 里取出「属于它自己那个版本」的那一段。
     *
     * 为什么需要：发版用的是 `body_path: RELEASE_NOTES.md`，而那个文件是累加的 ——
     * v1.15.6 的 body 里同时带着 v1.15.5、v1.15.4……一路到很早的版本。
     * 直接把多条 body 拼起来会大面积重复，所以按 `## vX.Y.Z` 标题切段，
     * 只取和本条 tag 相同的那一段。
     *
     * body 里一个版本标题都没有（发版时只写了「### 修复」这种小节）时，
     * 整段 body 就是这一版自己的内容，原样返回。
     * 有版本标题但没有匹配本 tag 的，返回空串 —— 宁可少一条，也不能把别的版本算到它头上。
     */
    fun extractOwnSection(body: String, version: String): String {
        val target = normalizeVersion(version)
        val lines = body.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val headings = lines.mapIndexedNotNull { i, line ->
            VERSION_HEADING.matchEntire(line.trimEnd())?.let { i to it.groupValues[1] }
        }
        if (headings.isEmpty()) return body

        val idx = headings.indexOfFirst { normalizeVersion(it.second) == target }
        if (idx < 0) return ""

        val from = headings[idx].first + 1
        val to = headings.getOrNull(idx + 1)?.first ?: lines.size
        return lines.subList(from, to).joinToString("\n")
    }

    /**
     * markdown → 适合在 App 里显示的纯文本。
     *
     * 保留：「·」列表、小节标题文字（加 [SECTION_PREFIX] 前缀）。
     * 去掉：标题的 #、加粗/斜体的星号、反引号、链接地址、引用记号、
     *       「更新内容：」这种每版都有的空话行、HTML 注释。
     */
    fun toPlainText(markdown: String): String {
        val cleaned = HTML_COMMENT.replace(
            markdown.replace("\r\n", "\n").replace('\r', '\n'),
            ""
        )
        val out = mutableListOf<String>()
        for (raw in cleaned.split('\n')) {
            var line = raw.trimEnd()
            if (line.isBlank()) {
                out.add("")
                continue
            }
            if (NOISE_LINE.matches(line)) continue
            // 版本标题行交给 merge 统一加小标题，正文里不重复出现
            if (VERSION_HEADING.matchEntire(line) != null) continue

            line = BLOCKQUOTE.replace(line, "")
            line = LIST_MARKER.replace(line, "· ")

            val sub = SUB_HEADING.matchEntire(line)
            line = if (sub != null) {
                SECTION_PREFIX + stripInline(sub.groupValues[1])
            } else {
                stripInline(line)
            }
            out.add(line.trimEnd())
        }

        // 连续空行压成一行，首尾空行去掉
        val compact = mutableListOf<String>()
        for (line in out) {
            if (line.isBlank() && compact.lastOrNull()?.isBlank() == true) continue
            compact.add(line)
        }
        while (compact.isNotEmpty() && compact.first().isBlank()) compact.removeAt(0)
        while (compact.isNotEmpty() && compact.last().isBlank()) compact.removeAt(compact.size - 1)
        return compact.joinToString("\n")
    }

    private fun stripInline(text: String): String {
        var t = text
        t = IMAGE_INLINE.replace(t) { it.groupValues[1] }
        t = LINK_INLINE.replace(t) { it.groupValues[1] }
        // 反复替换，处理 **外层包 *内层* ** 这类嵌套
        var guard = 0
        while (guard++ < 4) {
            val next = EMPHASIS.replace(t) { it.groupValues[2] }
            if (next == t) break
            t = next
        }
        t = t.replace("**", "").replace("__", "")
        return t.replace("`", "")
    }

    // ---------------------------------------------------------------- 合并

    /**
     * 把若干条 release（调用方保证已按新→旧排好）合并成一段显示文本。
     *
     * 每个版本前加一行 `【vX.Y.Z】` 小标题；总长度超过 [MAX_LENGTH] 时截断，
     * 并在末尾标注 [TRUNCATE_HINT] —— 排序是新→旧，所以被截掉的正好是更早的版本。
     */
    fun merge(entries: List<ReleaseEntry>): MergedNotes {
        // 内部再排一次：调用方传错顺序时最多是显示乱序，不会把「更早的版本」截不掉。
        val ordered = entries.sortedWith(
            Comparator { a, b ->
                compareVersions(normalizeVersion(b.tagName), normalizeVersion(a.tagName))
            }
        )
        val blocks = ordered.mapNotNull { entry ->
            val v = normalizeVersion(entry.tagName)
            if (v.isEmpty()) return@mapNotNull null
            val text = toPlainText(extractOwnSection(entry.body, v))
            if (text.isBlank()) null
            else "$VERSION_TITLE_PREFIX" + "v$v" + VERSION_TITLE_SUFFIX + "\n" + text
        }
        if (blocks.isEmpty()) return MergedNotes("", 0, false)

        val budget = MAX_LENGTH - TRUNCATE_HINT.length - 1
        val sb = StringBuilder()
        var count = 0
        var truncated = false

        for (block in blocks) {
            val sep = if (sb.isEmpty()) "" else "\n\n"
            if (sb.length + sep.length + block.length <= budget) {
                sb.append(sep).append(block)
                count++
                continue
            }
            // 整块放不下：按行塞到预算用完为止
            val remain = budget - sb.length - sep.length
            if (remain >= MIN_PARTIAL_CHARS) {
                val partial = StringBuilder()
                for (line in block.split('\n')) {
                    val add = if (partial.isEmpty()) line else "\n" + line
                    if (partial.length + add.length > remain) break
                    partial.append(add)
                }
                if (partial.isNotEmpty()) {
                    sb.append(sep).append(partial)
                    count++
                }
            }
            truncated = true
            break
        }

        if (truncated) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(TRUNCATE_HINT)
        }
        return MergedNotes(sb.toString(), count, truncated)
    }

    /**
     * 一步到位：选区间 + 合并。
     *
     * 区间里一条都没有时（当前版本的 release 不在列表里、或者它没带 apk 包），
     * 退回显示最新那一版的内容 —— 总比「本版更新内容」整块空白好。
     * 但只在 latest >= current 时才退，当前版本比线上还新时不拿旧日志冒充本版。
     */
    fun build(entries: List<ReleaseEntry>, current: String, latest: String): MergedNotes {
        val picked = selectRange(entries, current, latest)
        val merged = merge(picked)
        if (merged.text.isNotBlank()) return merged

        if (compareVersions(normalizeVersion(latest), normalizeVersion(current)) > 0) {
            latestEntry(entries)?.let { return merge(listOf(it)) }
        }
        return MergedNotes("", 0, false)
    }
}
