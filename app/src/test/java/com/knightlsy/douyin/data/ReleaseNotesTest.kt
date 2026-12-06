package com.knightlsy.douyin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReleaseNotes] 的测试：版本比较、区间筛选、markdown 清理、合并与截断。
 *
 * 重点回归点：
 * - 版本号必须数值比较（1.15.10 > 1.15.9，字符串比较会反过来）；
 * - 跨版本时区间是「当前之后、最新之前（含）」，且不包含比当前更旧的版本；
 * - 草稿 / 预发布 / 没有 apk 包的 release 不能进日志；
 * - body 是累加的（发版用 body_path: RELEASE_NOTES.md），合并时必须只取属于自己那一段，
 *   否则同一个版本会在多个版本标题下重复出现；
 * - 超长必须截断并给出省略提示，不能把界面撑爆。
 */
class ReleaseNotesTest {

    private fun entry(tag: String, body: String = "", draft: Boolean = false,
                      prerelease: Boolean = false, hasApk: Boolean = true) =
        ReleaseEntry(tagName = tag, body = body, draft = draft,
            prerelease = prerelease, hasApk = hasApk)

    // ---------------- 版本比较 ----------------

    @Test
    fun `版本号按数值比较_字符串比较会判反`() {
        assertTrue(ReleaseNotes.compareVersions("1.15.10", "1.15.9") > 0)
        assertTrue(ReleaseNotes.compareVersions("1.15.9", "1.15.10") < 0)
        assertEquals(0, ReleaseNotes.compareVersions("1.15.7", "1.15.7"))
    }

    @Test
    fun `缺段按0处理`() {
        assertTrue(ReleaseNotes.compareVersions("1.15", "1.15.1") < 0)
        assertTrue(ReleaseNotes.compareVersions("1.16", "1.15.9") > 0)
    }

    @Test
    fun `tag上的v前缀被归一`() {
        assertEquals("1.15.7", ReleaseNotes.normalizeVersion("v1.15.7"))
        assertEquals("1.15.7", ReleaseNotes.normalizeVersion(" 1.15.7 "))
    }

    // ---------------- 过滤 ----------------

    @Test
    fun `草稿_预发布_无apk_带横线tag都不进日志`() {
        val dirty = listOf(
            entry("v1.16.0", "x", draft = true),
            entry("v1.16.1", "x", prerelease = true),
            entry("v1.16.2-beta", "x"),
            entry("v1.16.3", "x", hasApk = false),
            entry("", "x"),
            entry("v1.16.4", "x"),
        )
        assertEquals("v1.16.4", ReleaseNotes.latestEntry(dirty)?.tagName)
    }

    // ---------------- 区间筛选 ----------------

    private val tags = listOf(
        "v1.15.7", "v1.15.6", "v1.15.5", "v1.15.4",
        "v1.15.3", "v1.15.2", "v1.15.1", "v1.15.0", "v1.14.24"
    )

    private val all = tags.map { entry(it, "### 修复\n· $it 的修复") }

    @Test
    fun `跨版本保留区间内全部版本_从新到旧`() {
        val picked = ReleaseNotes.selectRange(all, "1.15.0", "1.15.7")
        assertEquals(
            listOf("1.15.7", "1.15.6", "1.15.5", "1.15.4", "1.15.3", "1.15.2", "1.15.1"),
            picked.map { ReleaseNotes.normalizeVersion(it.tagName) }
        )
    }

    @Test
    fun `已是最新只保留当前版本`() {
        val picked = ReleaseNotes.selectRange(all, "1.15.7", "1.15.7")
        assertEquals(listOf("1.15.7"), picked.map { ReleaseNotes.normalizeVersion(it.tagName) })
    }

    @Test
    fun `不包含比当前更旧的版本`() {
        val picked = ReleaseNotes.selectRange(all, "1.15.3", "1.15.7")
        assertTrue(picked.none {
            ReleaseNotes.compareVersions(ReleaseNotes.normalizeVersion(it.tagName), "1.15.3") <= 0
        })
    }

    @Test
    fun `当前比线上还新时区间为空`() {
        assertTrue(ReleaseNotes.selectRange(all, "1.16.0", "1.15.7").isEmpty())
    }

    // ---------------- body 切段 ----------------

    @Test
    fun `累加body只取属于自己那一段`() {
        val body = """
            更新内容：

            ## v1.15.7

            ### 修复
            · 新版修复

            ## v1.15.6

            ### 修复
            · 旧版修复
        """.trimIndent()
        val own = ReleaseNotes.extractOwnSection(body, "1.15.6")
        assertTrue(own.contains("旧版修复"))
        assertFalse(own.contains("新版修复"))
    }

    @Test
    fun `body里没有版本标题时整段归属自己`() {
        val body = "### 修复\n· 只有这一版的内容"
        assertTrue(ReleaseNotes.extractOwnSection(body, "1.15.7").contains("只有这一版的内容"))
    }

    // ---------------- markdown 清理 ----------------

    @Test
    fun `清理markdown记号并保留圆点列表`() {
        val md = """
            更新内容：

            ## v1.15.7

            ### 修复
            · **设置项**无法保存
            - 普通列表项

            ### 说明
            · 见 [这里](https://example.com) 或 `code`
            > 引用行
        """.trimIndent()
        val plain = ReleaseNotes.toPlainText(ReleaseNotes.extractOwnSection(md, "1.15.7"))

        assertFalse(plain.contains("## v1.15.7"))
        assertFalse(plain.contains("更新内容"))
        assertTrue(plain.contains("▍修复"))
        assertTrue(plain.contains("▍说明"))
        assertTrue(plain.contains("· 设置项无法保存"))
        assertTrue(plain.contains("· 普通列表项"))
        assertTrue(plain.contains("见 这里 或 code"))
        assertFalse(plain.contains("https://"))
        assertFalse(plain.contains("`"))
        assertFalse(plain.contains(">"))
    }

    // ---------------- 合并与截断 ----------------

    @Test
    fun `合并后每个版本一行小标题_且不重复`() {
        val merged = ReleaseNotes.build(all, "1.15.0", "1.15.7")
        assertEquals(7, merged.versionCount)
        assertFalse(merged.truncated)
        assertTrue(merged.text.startsWith("【v1.15.7】"))
        assertTrue(merged.text.indexOf("【v1.15.7】") < merged.text.indexOf("【v1.15.1】"))
        assertEquals(1, merged.text.split("【v1.15.5】").size - 1)
        // 区间外的版本不能出现
        assertFalse(merged.text.contains("【v1.15.0】"))
        assertFalse(merged.text.contains("【v1.14"))
    }

    @Test
    fun `已是最新时只合并一条`() {
        val merged = ReleaseNotes.build(all, "1.15.7", "1.15.7")
        assertEquals(1, merged.versionCount)
        assertFalse(merged.truncated)
    }

    @Test
    fun `超长截断并标注省略_保留的是新版本`() {
        val huge = (1..40).map { i ->
            entry(
                "v2.0.$i",
                "### 修复\n" + (1..30).joinToString("\n") { "· 第 $i 版第 $it 条修复内容，用来把总长度顶上去" }
            )
        }
        val cut = ReleaseNotes.merge(huge)
        assertTrue(cut.truncated)
        assertTrue(cut.text.length <= ReleaseNotes.MAX_LENGTH)
        assertTrue(cut.text.trimEnd().endsWith(ReleaseNotes.TRUNCATE_HINT))
        assertTrue(cut.text.contains("【v2.0.40】"))
        assertFalse(cut.text.contains("【v2.0.1】"))
    }
}
