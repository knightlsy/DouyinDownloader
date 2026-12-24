package com.knightlsy.douyin.data

import android.util.Log
import java.util.regex.Pattern

/**
 * 把抖音各种来源的 JSON 解析成 [ContentInfo]。
 *
 * 两条路：正则直取 item_list（快），失败则 Gson 整树递归找（稳）。
 * RouterData 实测可达 47KB 且正则可能不命中，所以树解析是必需的兜底，不是冗余。
 */
internal object DouyinParser {
    /** 沿用 VideoRepo 这个 tag，保持日志过滤习惯不变。 */
    private const val TAG = "VideoRepo"

    private val gson by lazy { com.google.gson.Gson() }
    private val itemListPattern by lazy { Pattern.compile("\"item_list\"\\s*:\\s*\\[") }

    internal fun parseRouterData(json: String, contentId: String): ContentInfo? {
        val m = itemListPattern.matcher(json)
        if (m.find()) {
            val arr = DouyinJsonExtract.extractJsonArray(json, m.end() - 1)
            val items = arr?.let {
                try { gson.fromJson(it, Array<ItemObj?>::class.java)?.filterNotNull()?.toTypedArray() } catch (_: Exception) { null }
            }
            if (!items.isNullOrEmpty()) {
                // 只接受 aweme_id 等于目标 contentId 的 item：推荐流会混入
                // 其他作品，精确 id 找不到时取第一个有效 item 会下错作品，
                // 宁可报解析失败。短链在 extractVideoId 已解跳到最终地址
                // 再抽 id，contentId 本就是最终作品 id，不存在「重定向后
                // id 变了」需要放宽的正常路径。
                val target = items.firstOrNull { it.aweme_id == contentId }
                Log.d(TAG, "Router item: target=${target != null} total=${items.size}")
                val info = target?.toContentInfo()
                if (info != null) return info
                // 继续落树兜底（树解析同样只认精确 id）
                ParseDiag.log("正则分支无精确id或item无效, 走树解析")
            }
        }
        // 正则没命中 item_list（结构变化/嵌套转义），退化为 gson 整体解析后递归找数据块。
        // 2026-09 实测 App 端 routerData 可达 47KB 且正则不命中，此兜底能直接定位 item_list /
        // aweme_detail / videoInfoRes 等任意嵌套层级里的数据。
        return parseJsonTree(json, contentId)
    }

    /** 深度优先: 只找 aweme_id 精确匹配 contentId 的 item，找不到返回 null */
    internal fun findItemInTree(el: com.google.gson.JsonElement?, contentId: String): com.google.gson.JsonObject? {
        if (el == null || !el.isJsonObject) {
            if (el != null && el.isJsonArray) {
                for (e in el.asJsonArray) findItemInTree(e, contentId)?.let { return it }
            }
            return null
        }
        val obj = el.asJsonObject
        val id = obj.get("aweme_id")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        if (id.isNotEmpty() && (obj.has("video") || obj.has("images"))) {
            // 第一优先: 精确匹配目标视频/图集（推荐流里会有大量其他视频的 item）
            if (id == contentId) return obj
        }
        // 命中 item_list/aweme_detail 容器时优先进入
        for (key in listOf("item_list", "aweme_detail", "aweme_details", "videoInfoRes", "items")) {
            obj.get(key)?.let { child -> findItemInTree(child, contentId)?.let { return it } }
        }
        // 无命中则遍历所有子节点
        for ((_, v) in obj.entrySet()) findItemInTree(v, contentId)?.let { return it }
        return null
    }

    /**
     * 只精确匹配 contentId：找不到或目标 item 无 url 都返回 null 报解析
     * 失败，不放宽到任一有效 item —— 推荐流里第一个有效 item 是别的
     * 作品，取了就是下错。短链已在抽 id 前解跳，contentId 是最终 id。
     */
    internal fun parseJsonTree(json: String, contentId: String): ContentInfo? = try {
        val root = gson.fromJson(json, com.google.gson.JsonElement::class.java)
        val obj = findItemInTree(root, contentId)
        if (obj == null) {
            ParseDiag.log("树解析: 无精确id的item")
            null
        } else {
            val item = gson.fromJson(obj, ItemObj::class.java)
            val info = item.toContentInfo()
            if (info != null) {
                Log.d(TAG, "Tree item (exact): id=${item.aweme_id}")
            } else {
                // url 被剥空的精确节点: 记录诊断
                ParseDiag.log("目标item存在但无url(风控剥空?)")
            }
            info
        }
    } catch (e: Exception) {
        ParseDiag.log("树解析异常: ${e.message?.take(50)}")
        null
    }

    /**
     * 找第一个能转出有效内容的 item（url_list 非空）。
     * 不再用作解析兜底（精确 id 找不到必须失败，见 parseJsonTree），
     * 仅保留给单测与诊断；新代码不要拿它选作品。
     */
    internal fun findAnyValidItem(el: com.google.gson.JsonElement?): com.google.gson.JsonObject? {
        if (el == null) return null
        if (el.isJsonArray) {
            for (e in el.asJsonArray) findAnyValidItem(e)?.let { return it }
            return null
        }
        if (!el.isJsonObject) return null
        val obj = el.asJsonObject
        val id = obj.get("aweme_id")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        if (id.isNotEmpty()) {
            val hasUrlVideo = (obj.getAsJsonObject("video")?.getAsJsonObject("play_addr")
                ?.getAsJsonArray("url_list")?.size() ?: 0) > 0
            val hasUrlImages = obj.getAsJsonArray("images")?.any { img ->
                ((img as? com.google.gson.JsonObject)?.getAsJsonArray("url_list")?.size() ?: 0) > 0
            } == true
            if (hasUrlVideo || hasUrlImages) return obj
        }
        for (key in listOf("item_list", "aweme_detail", "aweme_details", "videoInfoRes", "items")) {
            obj.get(key)?.let { child -> findAnyValidItem(child)?.let { return it } }
        }
        for ((_, v) in obj.entrySet()) findAnyValidItem(v)?.let { return it }
        return null
    }

    /**
     * 只选精确匹配 contentId 的 item，没有返回 null（调用方继续走其它
     * 分支，最终报解析失败）。裸数组与包裹分支共用；推荐流混入多条时
     * 绝不退回第一个有效 item，那是别的作品。
     */
    private fun chooseItem(items: List<ItemObj>, contentId: String): ItemObj? =
        items.firstOrNull { it.aweme_id == contentId }

    internal fun parseItemList(json: String, contentId: String): ContentInfo? {
        try {
            // 显式 null 元素 Gson 会原样塞进数组，先滤掉（审查条目 50）
            val arr = gson.fromJson(json, Array<ItemObj?>::class.java)
                ?.filterNotNull()?.toTypedArray()
            if (!arr.isNullOrEmpty()) {
                // 只认目标 id（与包裹分支共用 chooseItem），无精确匹配不取别的作品
                val chosen = chooseItem(arr.toList(), contentId)
                Log.d(TAG, "Array item: target=${chosen != null} total=${arr.size}")
                chosen?.toContentInfo()?.let { return it }
            }
        } catch (_: Exception) {}
        try {
            val obj = gson.fromJson(json, ItemObj::class.java)
            // 单对象也必须 id 精确匹配，否则是别的作品的数据
            if (obj.aweme_id == contentId) return obj.toContentInfo()
        } catch (_: Exception) {}
        try {
            val root = gson.fromJson(json, com.google.gson.JsonObject::class.java)
            // WebView 通道新增来源：iteminfo 的 {item_list:[...]}、slidesinfo 可能的 {aweme_details:[...]}
            for (key in listOf("item_list", "aweme_details", "aweme_list")) {
                val arrEl = root.getAsJsonArray(key) ?: continue
                if (arrEl.size() == 0) continue
                val items = arrEl.mapNotNull { el ->
                    try { gson.fromJson(el, ItemObj::class.java) } catch (_: Exception) { null }
                }
                if (items.isEmpty()) continue
                // 与裸数组分支同一规则：只认精确匹配 contentId 的 item，
                // 无匹配继续看下一个容器，最终报解析失败，不取别的作品
                val chosen = chooseItem(items, contentId)
                if (chosen != null) {
                    Log.d(TAG, "Wrapped item ($key): id=${chosen.aweme_id} total=${items.size}")
                    chosen.toContentInfo()?.let { return it }
                    // 目标 item 无有效 url（风控剥空）：继续走后面的分支
                }
            }
            val detail = root.getAsJsonObject("aweme_detail") ?: return parseJsonTree(json, contentId)
            val obj = gson.fromJson(detail, ItemObj::class.java)
            // aweme_detail 也必须 id 精确匹配，不匹配落树解析（同样只认精确 id）
            if (obj.aweme_id == contentId) return obj.toContentInfo()
            return parseJsonTree(json, contentId)
        } catch (_: Exception) {}
        return parseJsonTree(json, contentId)
    }
}
