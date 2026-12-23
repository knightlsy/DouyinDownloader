package com.knightlsy.douyin.data

/**
 * 从 HTML / JSON 文本里按括号配对切出完整对象或数组。
 *
 * 纯字符串处理，不依赖网络、不依赖 Gson —— 这是最容易也最该写单测的一层。
 * 抖音改版时最先崩的就是这里，所以从 VideoRepository 里单独提出来。
 */
internal object DouyinJsonExtract {

    internal fun extractRouterData(html: String): String? {
        val marker = "window._ROUTER_DATA = "
        val idx = html.indexOf(marker)
        if (idx < 0) return null
        return extractJsonObject(html, idx + marker.length)
    }

    /**
     * 切出 `"item_list"` 键对应的数组（审查 D7）。
     *
     * 旧版找到第一个 `"item_list"` 就一路扫到下一个 `[` —— 键值是
     * null（风控剥空）、对象或字符串时，会把后面无关字段的数组
     * （推荐流/标签之类）误当 item_list 切出来，下游解析出错误内容
     * 或整单失败。现在逐个候选键校验：键后跳空白必须是 `:`，
     * 值跳空白后必须确为 `[`，否则跳过这个候选找下一个。
     * 空数组 `[]` 是合法但无数据的形态（挖空页）：先记下继续找，
     * 后面有非空数组优先用它，全程只有空数组才返回 `[]`
     * （上层靠它区分「挖空」与「没找到」）。
     */
    internal fun extractItemList(html: String): String? {
        val key = "\"item_list\""
        var searchFrom = 0
        var emptyArray: String? = null
        while (true) {
            val idx = html.indexOf(key, searchFrom)
            if (idx < 0) return emptyArray
            var pos = idx + key.length
            while (pos < html.length && html[pos].isWhitespace()) pos++
            if (pos >= html.length || html[pos] != ':') {
                // 不是键值对（如字符串里提到 item_list、或 "item_list_xxx" 的前缀），跳过
                searchFrom = idx + key.length
                continue
            }
            pos++
            while (pos < html.length && html[pos].isWhitespace()) pos++
            if (pos >= html.length || html[pos] != '[') {
                // 值是 null / 对象 / 字符串等非数组：错位候选，找下一个键
                searchFrom = idx + key.length
                continue
            }
            val array = extractJsonArray(html, pos)
            if (array == null) {
                // 数组未闭合（截断）：这个候选作废，继续找后面的键
                searchFrom = idx + key.length
                continue
            }
            if (array.trim().removeSurrounding("[", "]").isBlank()) {
                if (emptyArray == null) emptyArray = array
                searchFrom = pos + array.length
                continue
            }
            return array
        }
    }

    internal fun extractJsonObject(json: String, start: Int): String? {
        if (start >= json.length || json[start] != '{') return null
        var depth = 0; var inStr = false; var esc = false
        for (i in start until json.length) {
            val c = json[i]
            if (esc) { esc = false; continue }
            if (c == '\\' && inStr) { esc = true; continue }
            if (c == '"') { inStr = !inStr; continue }
            if (inStr) continue
            if (c == '{') depth++ else if (c == '}') { depth--; if (depth == 0) return json.substring(start, i + 1) }
        }
        return null
    }

    internal fun extractJsonArray(json: String, start: Int): String? {
        if (start >= json.length || json[start] != '[') return null
        var depth = 0; var inStr = false; var esc = false
        for (i in start until json.length) {
            val c = json[i]
            if (esc) { esc = false; continue }
            if (c == '\\' && inStr) { esc = true; continue }
            if (c == '"') { inStr = !inStr; continue }
            if (inStr) continue
            if (c == '[') depth++ else if (c == ']') { depth--; if (depth == 0) return json.substring(start, i + 1) }
        }
        return null
    }
}
