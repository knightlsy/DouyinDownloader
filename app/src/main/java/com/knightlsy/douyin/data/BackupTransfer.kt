package com.knightlsy.douyin.data

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.knightlsy.douyin.ui.theme.AuroraConfig
import com.knightlsy.douyin.ui.theme.AuroraStore
import com.zz.douyin.FilterPreferences
import com.zz.douyin.SparkPreferences
import com.zz.douyin.XposedServiceBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * 历史与设置的导出 / 导入（审查条目 29）。
 *
 * 格式：带 version + type 的 JSON。导入只认白名单字段、逐项校验类型与范围，
 * 校验不过的条目跳过计数，不整包失败；应用设置前先快照，写一半抛异常就回滚。
 *
 * 不包含任何云端相关内容：历史导出就是本地记录本身，设置导出是本地偏好
 * + 抖音增强/续火花的远程偏好白名单键。
 */
object BackupTransfer {

    const val FORMAT_VERSION = 1
    private const val MAX_HISTORY_ITEMS = 5000
    private const val MAX_TEXT = 2000

    data class ImportResult(
        val imported: Int,
        val skipped: Int,
        /** 设置导入时远程偏好（抖音增强/续火花）是否也写进去了；历史导入恒 true。 */
        val remoteApplied: Boolean = true,
        /** 设置导入带回的主题模式（需要 UI 层走 ViewModel 切换），无则 null。 */
        val themeMode: ThemeMode? = null,
    )

    /* ───────────────── 历史 ───────────────── */

    fun exportHistory(context: Context): String {
        val items = HistoryRepository(context).getAll()
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("contentId", item.contentId)
                    .put("title", item.title)
                    .put("author", item.author)
                    .put("coverUrl", item.coverUrl)
                    .put("contentType", item.contentType.name)
                    .put("kind", item.kind)
                    .put("originalUrl", item.originalUrl)
                    .put("downloadTime", item.downloadTime)
                    .put("downloadedFiles", JSONArray(item.downloadedFiles))
                    .put("source", item.source),
            )
        }
        return JSONObject()
            .put("version", FORMAT_VERSION)
            .put("type", "history")
            .put("exportedAt", System.currentTimeMillis())
            .put("items", array)
            .toString(2)
    }

    /**
     * 导入历史。全部落 Room，id 改写为 `imported-<source>-<contentId>-<kind>`
     * ——保留 xposed- 前缀的话删除时会被当成 JSONL 记录分流，Room 行
     * 永远删不掉；source/kind 编码进 id 是因为 Room 没这两列，
     * 读回时按 id 还原（见 HistoryRepository.enrichStoredItem）。
     * 同 id 覆盖（重复导入不堆重复条目）。
     */
    fun importHistory(context: Context, json: String): ImportResult {
        val root = JSONObject(json)
        require(root.optInt("version", -1) == FORMAT_VERSION) { "不支持的历史文件版本" }
        require(root.optString("type") == "history") { "这不是历史导出文件" }
        val array = root.optJSONArray("items") ?: JSONArray()
        val parsed = mutableListOf<DownloadHistoryItem>()
        var skipped = 0
        for (i in 0 until minOf(array.length(), MAX_HISTORY_ITEMS)) {
            val item = parseHistoryItem(array.optJSONObject(i))
            if (item == null) skipped++ else parsed += item
        }
        if (array.length() > MAX_HISTORY_ITEMS) {
            skipped += array.length() - MAX_HISTORY_ITEMS
        }
        val written = HistoryRepository(context).addAll(parsed)
        return ImportResult(imported = written, skipped = skipped)
    }

    private fun parseHistoryItem(obj: JSONObject?): DownloadHistoryItem? {
        if (obj == null) return null
        val contentId = obj.optString("contentId").trim()
        if (contentId.isEmpty() || contentId.length > 64) return null
        val contentType = runCatching {
            ContentType.valueOf(obj.optString("contentType"))
        }.getOrNull() ?: return null
        val rawId = obj.optString("id").trim().substringBefore("#")
        // kind 保留导出值（含 App 独有的 cover）；旧文件没有 kind 时
        // 先按 id 后缀推（app-<cid>-audio 的 contentType 还是 VIDEO，
        // 按类型推会把音频/封面误记成视频），再按 contentType 兜底。
        val kind = normalizeHistoryKind(obj.optString("kind")).ifEmpty {
            normalizeHistoryKind(rawId.substringAfterLast("-", ""))
        }.ifEmpty {
            when (contentType) {
                ContentType.VIDEO -> "video"
                ContentType.IMAGE_COLLECTION -> "image"
                ContentType.AUDIO -> "audio"
                ContentType.LIVE -> "live"
            }
        }
        // source 保留导出值（白名单 app/xposed）；旧文件缺失时按 id 前缀推。
        // 以前这里写死 SOURCE_APP，导入的模块记录丢了「模块」角标，
        // 且与 App 同作品记录在合并去重时互斥（审查 H4）。
        val source = obj.optString("source").trim().lowercase()
            .takeIf {
                it == ModuleHistoryReader.SOURCE_APP ||
                    it == ModuleHistoryReader.SOURCE_XPOSED
            }
            ?: if (rawId.startsWith("xposed-")) {
                ModuleHistoryReader.SOURCE_XPOSED
            } else {
                ModuleHistoryReader.SOURCE_APP
            }
        val filesArray = obj.optJSONArray("downloadedFiles")
        val files = buildList {
            if (filesArray != null) {
                for (i in 0 until minOf(filesArray.length(), 200)) {
                    val entry = filesArray.optString(i).trim()
                    if (entry.isNotEmpty() && entry.length <= MAX_TEXT) add(entry)
                }
            }
        }
        // id 编码 source+kind 落 Room（表里没这两列，读回时
        // HistoryRepository.enrichStoredItem 按 id 还原）。
        // 不能保留 xposed- 前缀：删除时会被分流到 JSONL，Room 行删不掉。
        // 同 (contentId, source, kind) 重复导入同 id 覆盖，不堆重复行。
        val id = "imported-$source-$contentId-$kind"
        return DownloadHistoryItem(
            id = id,
            contentId = contentId,
            title = obj.optString("title").take(MAX_TEXT),
            author = obj.optString("author").take(200),
            coverUrl = obj.optString("coverUrl").take(MAX_TEXT),
            contentType = contentType,
            originalUrl = obj.optString("originalUrl").take(MAX_TEXT),
            downloadTime = obj.optLong("downloadTime", 0L)
                .coerceIn(0L, System.currentTimeMillis()),
            downloadedFiles = files,
            source = source,
            kind = kind,
        )
    }

    /* ───────────────── 设置 ───────────────── */

    /** 远程偏好白名单：抖音增强（content_filter）可导出的键。 */
    private val filterBoolKeys = listOf(
        FilterPreferences.KEY_MODULE_ENABLED,
        FilterPreferences.KEY_IMMERSIVE_ENABLED,
        FilterPreferences.KEY_BLOCK_DOUBLE_TAP,
        FilterPreferences.KEY_SKIP_ADS,
        FilterPreferences.KEY_SKIP_IMAGES,
        FilterPreferences.KEY_SKIP_LIVES,
        FilterPreferences.KEY_SHOW_DANMAKU,
        FilterPreferences.KEY_DOUBLE_TAP_COMMENTS,
        FilterPreferences.KEY_HIDE_FLUX_COMPONENTS,
        FilterPreferences.KEY_COMMENT_DOWNLOAD,
        FilterPreferences.KEY_AD_SKIP_PLAYLET,
        FilterPreferences.KEY_AD_SKIP_MINIGAME,
        // 播完自动下一条 / 出错自动跳过（审查 S5：设置页有开关、
        // 备份白名单漏了，导出再导入这两项会悄悄回默认）
        FilterPreferences.KEY_AUTO_NEXT_ON_COMPLETE,
        FilterPreferences.KEY_AUTO_SKIP_ON_ERROR,
    )
    private val filterStringKeys = listOf(
        FilterPreferences.KEY_VIDEO_KEYWORDS,
        FilterPreferences.KEY_VIDEO_QUALITY,
        FilterPreferences.KEY_FLUX_BLOCKED_COMPONENTS,
        FilterPreferences.KEY_DOWNLOAD_NAMING,
        FilterPreferences.KEY_ALBUM_NAME,
    )

    /** 续火花（spark 组）可导出的键：开关/名单/模板/时段，不含一次性请求标记。 */
    private val sparkBoolKeys = listOf(
        SparkPreferences.KEY_ENABLED,
        SparkPreferences.KEY_AUTO_RUN,
        SparkPreferences.KEY_RENEW_STATE2,
        SparkPreferences.KEY_RENEW_STATE3,
        SparkPreferences.KEY_SKIP_GROUPS,
    )
    private val sparkIntKeys = listOf(
        SparkPreferences.KEY_MIN_DAYS,
        SparkPreferences.KEY_STATE3_MIN_DAYS,
        SparkPreferences.KEY_WINDOW_START_MIN,
        SparkPreferences.KEY_WINDOW_END_MIN,
        SparkPreferences.KEY_GAP_MIN_SEC,
        SparkPreferences.KEY_GAP_MAX_SEC,
        SparkPreferences.KEY_MAX_FAILURES,
        SparkPreferences.KEY_SEND_TIMEOUT_SEC,
    )
    private val sparkStringKeys = listOf(
        SparkPreferences.KEY_TEMPLATE,
        SparkPreferences.KEY_FORCED_RENEW,
        SparkPreferences.KEY_FORCED_SKIP,
    )

    fun exportSettings(context: Context): String {
        val download = DownloadSettings(context)
        val theme = ThemePreferences(context)
        AuroraStore.init(context)
        val aurora = AuroraStore.config.value
        val root = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("type", "settings")
            .put("exportedAt", System.currentTimeMillis())
            .put(
                "download",
                JSONObject()
                    .put("naming", download.naming().name)
                    .put("albumName", download.albumName())
                    .put("concurrency", download.concurrency())
                    .put("mobilePolicy", download.mobilePolicy().name)
                    .put("autoParseClipboard", download.autoParseClipboard())
                    .put("shareAutoDownload", download.shareAutoDownload())
                    // 保存画质（审查 S5：与首页/设置页共用键，备份漏了）
                    .put("saveQuality", download.saveQuality().key),
            )
            .put(
                "appearance",
                JSONObject()
                    .put("themeMode", theme.mode().name)
                    // 背景光晕也是外观设置，漏导会让导入后配色悄悄回默认
                    .put(
                        "auroraLight",
                        JSONArray(aurora.lightColors.map { "%08X".format(it.toArgb()) }),
                    )
                    .put(
                        "auroraDark",
                        JSONArray(aurora.darkColors.map { "%08X".format(it.toArgb()) }),
                    )
                    .put("auroraSpeed", aurora.speed.toDouble()),
            )
        // 远程偏好拿不到（增强未连接）就不写这两节，导入时只应用本地部分
        XposedServiceBridge.prefs()?.let { prefs ->
            root.put("filter", dumpPrefs(prefs, filterBoolKeys, emptyList(), filterStringKeys))
        }
        XposedServiceBridge.prefs(SparkPreferences.NAME)?.let { prefs ->
            root.put("spark", dumpPrefs(prefs, sparkBoolKeys, sparkIntKeys, sparkStringKeys))
        }
        return root.toString(2)
    }

    private fun dumpPrefs(
        prefs: android.content.SharedPreferences,
        boolKeys: List<String>,
        intKeys: List<String>,
        stringKeys: List<String>,
    ): JSONObject {
        val obj = JSONObject()
        val all = prefs.all
        boolKeys.forEach { key -> (all[key] as? Boolean)?.let { obj.put(key, it) } }
        intKeys.forEach { key -> (all[key] as? Int)?.let { obj.put(key, it) } }
        stringKeys.forEach { key -> (all[key] as? String)?.let { obj.put(key, it) } }
        return obj
    }

    /**
     * 导入设置。先校验整包再动手；本地部分快照回滚，远程部分未连接时
     * 跳过并在结果里标 remoteApplied=false（界面要如实告诉用户）。
     */
    fun importSettings(context: Context, json: String): ImportResult {
        val root = JSONObject(json)
        require(root.optInt("version", -1) == FORMAT_VERSION) { "不支持的设置文件版本" }
        require(root.optString("type") == "settings") { "这不是设置导出文件" }

        val download = DownloadSettings(context)
        val theme = ThemePreferences(context)
        // 快照：写一半失败时回滚到导入前
        val snapshot = Snapshot(
            naming = download.naming(),
            album = download.albumName(),
            concurrency = download.concurrency(),
            mobilePolicy = download.mobilePolicy(),
            autoParse = download.autoParseClipboard(),
            shareAuto = download.shareAutoDownload(),
            saveQuality = download.saveQuality(),
        )

        var applied = 0
        var skipped = 0
        var themeMode: ThemeMode? = null
        try {
            root.optJSONObject("download")?.let { obj ->
                obj.optString("naming").takeIf { it.isNotEmpty() }?.let { raw ->
                    val value = runCatching { NamingTemplate.valueOf(raw) }.getOrNull()
                    if (value != null) { download.setNaming(value); applied++ } else skipped++
                }
                if (obj.has("albumName")) {
                    val album = obj.opt("albumName")
                    if (album is String && album.length <= 200) {
                        download.setAlbumName(album); applied++
                    } else skipped++
                }
                if (obj.has("concurrency")) {
                    val value = obj.optInt("concurrency", -1)
                    if (value in 1..DownloadSettings.MAX_CONCURRENCY) {
                        download.setConcurrency(value); applied++
                    } else skipped++
                }
                obj.optString("mobilePolicy").takeIf { it.isNotEmpty() }?.let { raw ->
                    val value = runCatching { MobilePolicy.valueOf(raw) }.getOrNull()
                    if (value != null) { download.setMobilePolicy(value); applied++ } else skipped++
                }
                if (obj.has("autoParseClipboard")) {
                    val v = obj.opt("autoParseClipboard")
                    if (v is Boolean) {
                        download.setAutoParseClipboard(v); applied++
                    } else skipped++
                }
                if (obj.has("shareAutoDownload")) {
                    val v = obj.opt("shareAutoDownload")
                    if (v is Boolean) {
                        download.setShareAutoDownload(v); applied++
                    } else skipped++
                }
                if (obj.has("saveQuality")) {
                    // fromKey 对非法值回默认，导入校验不能靠它：
                    // 先确认键在枚举内，非法值跳过计数不静默改画质
                    val raw = obj.optString("saveQuality")
                    val value = SaveQuality.entries.firstOrNull { it.key == raw }
                    if (value != null) {
                        download.setSaveQuality(value); applied++
                    } else skipped++
                }
            }
            root.optJSONObject("appearance")?.let { obj ->
                obj.optString("themeMode").takeIf { it.isNotEmpty() }?.let { raw ->
                    themeMode = runCatching { ThemeMode.valueOf(raw) }.getOrNull()
                    if (themeMode != null) applied++ else skipped++
                }
                val light = parseAuroraColors(obj.optJSONArray("auroraLight"))
                val dark = parseAuroraColors(obj.optJSONArray("auroraDark"))
                val speedRaw = obj.opt("auroraSpeed")
                val speed = (speedRaw as? Number)?.toFloat()
                    ?.takeIf { it.isFinite() }?.coerceIn(0f, 2.5f)
                if (obj.has("auroraLight") || obj.has("auroraDark") ||
                    obj.has("auroraSpeed")
                ) {
                    if (light != null || dark != null || speed != null) {
                        AuroraStore.init(context)
                        AuroraStore.update { cur ->
                            AuroraConfig(
                                lightColors = light ?: cur.lightColors,
                                darkColors = dark ?: cur.darkColors,
                                speed = speed ?: cur.speed,
                            )
                        }
                        applied++
                    } else {
                        skipped++
                    }
                }
            }
        } catch (e: Exception) {
            // 回滚本地部分，不留半套设置
            download.setNaming(snapshot.naming)
            download.setAlbumName(snapshot.album)
            download.setConcurrency(snapshot.concurrency)
            download.setMobilePolicy(snapshot.mobilePolicy)
            download.setAutoParseClipboard(snapshot.autoParse)
            download.setShareAutoDownload(snapshot.shareAuto)
            download.setSaveQuality(snapshot.saveQuality)
            throw e
        }

        // 远程部分：命名/相册名同步值以本地刚导入的为准，其余按白名单写
        var remoteApplied = true
        val filterObj = root.optJSONObject("filter")
        val sparkObj = root.optJSONObject("spark")
        if (filterObj != null || sparkObj != null) {
            val filterPrefs = XposedServiceBridge.prefs()
            val sparkPrefs = XposedServiceBridge.prefs(SparkPreferences.NAME)
            if (filterObj != null) {
                if (filterPrefs == null) {
                    remoteApplied = false
                } else {
                    val (ok, bad, committed) = applyPrefs(
                        filterPrefs, filterObj, filterBoolKeys, emptyList(), filterStringKeys,
                    )
                    applied += ok; skipped += bad
                    if (!committed) remoteApplied = false
                    // 命名/相册名与本地保持一致（本地是事实源）
                    val synced = filterPrefs.edit()
                        .putString(FilterPreferences.KEY_DOWNLOAD_NAMING, download.naming().name)
                        .putString(FilterPreferences.KEY_ALBUM_NAME, download.albumName())
                        .commit()
                    if (!synced) remoteApplied = false
                }
            }
            if (sparkObj != null) {
                if (sparkPrefs == null) {
                    remoteApplied = false
                } else {
                    val (ok, bad, committed) = applyPrefs(
                        sparkPrefs, sparkObj, sparkBoolKeys, sparkIntKeys, sparkStringKeys,
                    )
                    applied += ok; skipped += bad
                    if (!committed) remoteApplied = false
                }
            }
        }
        return ImportResult(
            imported = applied,
            skipped = skipped,
            remoteApplied = remoteApplied,
            themeMode = themeMode,
        )
    }

    /** 光晕颜色数组：1–4 个 8 位十六进制 ARGB，非法整组作废。 */
    private fun parseAuroraColors(array: JSONArray?): List<Color>? {
        if (array == null || array.length() == 0 || array.length() > 4) return null
        val colors = mutableListOf<Color>()
        for (i in 0 until array.length()) {
            val raw = array.optString(i).trim()
            val value = raw.toLongOrNull(16) ?: return null
            if (raw.length > 8) return null
            colors += Color(value.toInt()).copy(alpha = 1f)
        }
        return colors
    }

    private data class Snapshot(
        val naming: NamingTemplate,
        val album: String,
        val concurrency: Int,
        val mobilePolicy: MobilePolicy,
        val autoParse: Boolean,
        val shareAuto: Boolean,
        val saveQuality: SaveQuality,
    )

    /**
     * 按白名单把 JSON 里的键写回远程偏好；类型不对的跳过计数。
     * 返回 (成功数, 跳过数, commit 是否成功)。
     */
    private fun applyPrefs(
        prefs: android.content.SharedPreferences,
        obj: JSONObject,
        boolKeys: List<String>,
        intKeys: List<String>,
        stringKeys: List<String>,
    ): Triple<Int, Int, Boolean> {
        var ok = 0
        var bad = 0
        val editor = prefs.edit()
        boolKeys.forEach { key ->
            if (obj.has(key)) {
                val value = obj.opt(key)
                if (value is Boolean) { editor.putBoolean(key, value); ok++ } else bad++
            }
        }
        intKeys.forEach { key ->
            if (obj.has(key)) {
                val value = obj.opt(key)
                // 时段/间隔类数值统一钳在合理范围，防导入文件写出离谱值
                if (value is Number) {
                    // 按字段钳到 hook 侧同一范围（SparkPreferences.Config），
                    // 时段写进 100000 这种值界面与实际行为会对不上
                    val range = when (key) {
                        SparkPreferences.KEY_WINDOW_START_MIN,
                        SparkPreferences.KEY_WINDOW_END_MIN -> 0..1439
                        SparkPreferences.KEY_GAP_MIN_SEC,
                        SparkPreferences.KEY_GAP_MAX_SEC -> 0..600
                        SparkPreferences.KEY_MAX_FAILURES -> 1..10
                        SparkPreferences.KEY_SEND_TIMEOUT_SEC -> 3..120
                        else -> 0..999
                    }
                    editor.putInt(key, value.toInt().coerceIn(range.first, range.last)); ok++
                } else bad++
            }
        }
        stringKeys.forEach { key ->
            if (obj.has(key)) {
                val value = obj.opt(key)
                if (value is String && value.length <= 10_000) {
                    editor.putString(key, value); ok++
                } else bad++
            }
        }
        if (!editor.commit()) {
            return Triple(0, ok + bad, false)
        }
        return Triple(ok, bad, true)
    }
}
