package com.knightlsy.douyin.data

import android.content.Context
import com.zz.douyin.SharedHistoryStore

class HistoryRepository(context: Context) {
    // 只用于把删除指令转给 JSONL 侧；applicationContext 避免持有 Activity 引用
    private val appContext = context.applicationContext
    private val dao = AppDatabase.getDatabase(context).historyDao()

    /**
     * 模块（hook）写下的记录。
     *
     * 合并之前这里走的是 ContentResolver 查另一个 App 的 Provider；
     * 现在模块就在本 APK 里，hook 把记录广播过来落成 JSONL，
     * 直接读自己文件即可 —— 不再有任何跨进程/跨应用查询。
     */
    private val moduleHistory = ModuleHistoryReader(context)

    // 模块记录解析缓存：JSONL 上限 2000 行，逐行 JSONObject 解析不便宜，
    // 分页翻页时不能每页重读重解析。loadHistory 刷新时失效重读，
    // 删除/清空后也失效，避免删掉的记录从缓存里回来。
    @Volatile
    private var cachedRemote: List<DownloadHistoryItem>? = null

    private fun remoteCached(): List<DownloadHistoryItem> =
        cachedRemote ?: moduleHistory.read().also { cachedRemote = it }

    /** 让下一次读取重新解析 JSONL（进页面刷新、删除、清空后调用）。 */
    fun invalidateModuleCache() {
        cachedRemote = null
        mergedCache = null
    }

    /**
     * 合并结果缓存（审查条目 42）：key = 搜索词+类型。
     * 此前每页都把本地 offset+limit 条与模块全量重新合并去重排序，
     * 翻页/全选是 O(n²)。现在同一过滤条件只合并一次，后续页直接切片；
     * 本地增删/模块失效时清缓存。代价：首次合并读本地全量匹配行
     * （SQL 仍做过滤，只是不再 LIMIT 截断——截断会让缓存里的合并结果
     * 缺尾巴，后面的页取不到）。历史量级（千级）下这笔账划算。
     */
    @Volatile
    private var mergedCache: Pair<String, List<DownloadHistoryItem>>? = null

    private fun merged(
        query: String,
        type: ContentType?,
        author: AuthorFilter? = null,
    ): List<DownloadHistoryItem> {
        val key = query + "\u0000" + (type?.name ?: "") + "\u0000" +
            (author?.let { it.secUid + "\u0000" + it.name } ?: "")
        mergedCache?.let { if (it.first == key) return it.second }
        val likeQuery = query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        // 作者聚合在合并后精确过滤：Room 侧先按搜索词/类型取，
        // 模块 JSONL 记录的 sec_uid 可能缺失，SQL 里写死会漏掉它们。
        val local = dao.getPage(likeQuery, type?.name, Int.MAX_VALUE, 0)
            .map { enrichStoredItem(it.toDownloadHistoryItem()) }
        val remote = remoteCached().filter { item ->
            (type == null || item.contentType == type) &&
                (query.isEmpty() ||
                    item.title.contains(query, ignoreCase = true) ||
                    item.author.contains(query, ignoreCase = true) ||
                    item.originalUrl.contains(query, ignoreCase = true) ||
                    item.contentId.contains(query, ignoreCase = true))
        }
        val result = mergeHistory(local, remote)
            .filter { author == null || matchesAuthor(it, author) }
        mergedCache = key to result
        return result
    }

    /** 是否有任何历史（本地或模块），给历史页决定搜索框/清空按钮显隐。 */
    fun hasAny(): Boolean = dao.count() > 0 || remoteCached().isNotEmpty()

    /**
     * 分页读一页合并后的历史（搜索/类型过滤在数据层完成）。
     *
     * 合并结果按过滤条件缓存（见 merged），本页只是切片；
     * 搜索覆盖全部历史，不像「只过滤已加载页」那样漏掉没翻到的记录。
     */
    fun getPage(
        query: String,
        type: ContentType?,
        limit: Int,
        offset: Int,
        author: AuthorFilter? = null,
    ): HistoryPage {
        val all = merged(query.trim(), type, author)
        val page = all.drop(offset).take(limit)
        return HistoryPage(page, all.size > offset + limit)
    }

    /**
     * 本应用的历史 + 模块在抖音里下载的历史，按
     * (contentId, source, kind) 去重、时间倒序（见 [mergeHistory]）。
     *
     * 模块记录不进 Room：它是 hook 侧写的 JSONL，随时可能被裁剪（上限 2000 行），
     * 当作「外部数据源合并进来」比「复制一份进数据库」更容易保持一致。
     */
    fun getAll(): List<DownloadHistoryItem> = merged("", null)

    /**
     * 某作者在历史里的聚合摘要（全部作品，不受当前搜索/类型过滤影响）：
     * 总数 + 各类型计数 + 最近下载时间，给作者聚合视图头部用。
     */
    fun authorSummary(author: AuthorFilter): AuthorSummary {
        val all = merged("", null, author)
        return AuthorSummary(
            total = all.size,
            video = all.count { it.contentType == ContentType.VIDEO },
            image = all.count { it.contentType == ContentType.IMAGE_COLLECTION },
            live = all.count { it.contentType == ContentType.LIVE },
            audio = all.count { it.contentType == ContentType.AUDIO },
            latestDownloadTime = all.maxOfOrNull { it.downloadTime } ?: 0L,
        )
    }

    /**
     * 写一条历史（同 id REPLACE）。
     *
     * [mergeExistingFiles] 为 true（选子集重下）或新文件清单比旧的短
     * （部分完成补下仍有失败）时与旧清单取并集保留其余文件 —— 直接
     * REPLACE 会把整条历史的文件清单覆盖成子集，旧文件还在相册里
     * 历史却找不到了。整作品重下且文件数不少于旧清单时照常覆盖，
     * 不把上一份的重复文件越积越多。
     */
    fun add(item: DownloadHistoryItem, mergeExistingFiles: Boolean = false) {
        val existing = dao.getById(item.id)?.toDownloadHistoryItem()
        val merged = if (existing != null &&
            (mergeExistingFiles ||
                item.downloadedFiles.size < existing.downloadedFiles.size)
        ) {
            item.copy(
                downloadedFiles = (existing.downloadedFiles + item.downloadedFiles)
                    .distinct()
            )
        } else {
            item
        }
        dao.insert(HistoryEntity.fromDownloadHistoryItem(merged))
        mergedCache = null
    }

    /** 导入历史批量写入（同 id 覆盖）。返回实际落库的 distinct 条数。 */
    fun addAll(items: List<DownloadHistoryItem>): Int {
        // 同一文件里同 id 多行时只留最新一行，计数与实际行数一致，
        // 不报「导入 N 条」实际只落了 N-1 行。
        val distinct = items.groupBy { it.id }.values
            .map { group -> group.maxByOrNull { it.downloadTime }!! }
        distinct.forEach { dao.insert(HistoryEntity.fromDownloadHistoryItem(it)) }
        mergedCache = null
        return distinct.size
    }

    /**
     * 删除记录，可选同时删本地文件（审查条目 29，默认不删文件由 UI 保证）。
     *
     * 文件先删、记录后删：文件删不掉（已被相册删掉/模块文件无权删）只计数，
     * 不阻止记录删除；结果如实返回给 UI 提示，不假装全删干净了。
     * 异常往上抛，ViewModel 据此回滚界面（条目 19）。
     */
    fun delete(ids: Set<String>, deleteFiles: Boolean = false): HistoryDeleteResult {
        // 先按去重键扩展：页面上看到的是合并去重后的一条，同一
        // (contentId, source, kind) 在 Room/JSONL 里可能还有被藏起来的
        // 旧记录（导入与本机各一份等）。只删可见 id，刷新后旧记录会
        // 「复活」。扩展到同键全部原始记录一并删，返回条数仍按可见
        // 条数计，与页面计数口径一致。
        val raw = rawItems()
        val targetKeys = raw.filter { it.id in ids }
            .map { Triple(it.contentId, effectiveSource(it), effectiveKind(it)) }
            .toSet()
        val expanded = raw.filter {
            Triple(it.contentId, effectiveSource(it), effectiveKind(it)) in targetKeys
        }
        val expandedIds = (ids + expanded.map { it.id }).toSet()
        var filesDeleted = 0
        var filesFailed = 0
        if (deleteFiles) {
            expanded.flatMap { it.downloadedFiles }.distinct().forEach { entry ->
                if (HistoryFiles.delete(appContext, entry)) filesDeleted++ else filesFailed++
            }
        }
        // 按 source 分流：id 以 xposed- 开头的记录只存在于 JSONL（不进 Room），
        // 只调 dao 的话删完刷新它们会原样回来。
        val (moduleIds, roomIds) = expandedIds.partition { it.startsWith("xposed-") }
        if (roomIds.isNotEmpty()) dao.deleteByIds(roomIds)
        if (moduleIds.isNotEmpty()) SharedHistoryStore.removeAll(appContext, moduleIds)
        invalidateModuleCache()
        return HistoryDeleteResult(ids.size, filesDeleted, filesFailed)
    }

    /** 两源全部原始记录（未去重），删除扩展与计数统一口径用。 */
    private fun rawItems(): List<DownloadHistoryItem> {
        val local = dao.getPage("", null, Int.MAX_VALUE, 0)
            .map { enrichStoredItem(it.toDownloadHistoryItem()) }
        return local + remoteCached()
    }

    /** 清空全部记录，可选同时删本地文件。语义同 [delete]。 */
    fun clear(deleteFiles: Boolean = false): HistoryDeleteResult {
        var filesDeleted = 0
        var filesFailed = 0
        // 删文件覆盖全部原始记录（含被去重藏起来的旧记录的文件），
        // 条数则按合并口径（见下）
        val all = if (deleteFiles) rawItems() else emptyList()
        if (deleteFiles) {
            all.flatMap { it.downloadedFiles }.distinct().forEach { entry ->
                if (HistoryFiles.delete(appContext, entry)) filesDeleted++ else filesFailed++
            }
        }
        // 条数按合并去重后的口径计，与页面 totalCount（getAll().size）
        // 一致；原来 dao.count()+模块原始行数会把被去重藏起来的旧
        // 记录也算进去，「共 N 条」与「已清空 M 条」对不上。
        val count = getAll().size
        dao.deleteAll()
        SharedHistoryStore.clear(appContext)
        invalidateModuleCache()
        return HistoryDeleteResult(count, filesDeleted, filesFailed)
    }
}

/** 删除结果：记录条数 + 文件删除成功/失败数，UI 据此如实提示。 */
data class HistoryDeleteResult(
    val records: Int,
    val filesDeleted: Int = 0,
    val filesFailed: Int = 0,
)

/** 一页历史 + 是否还有下一页。 */
data class HistoryPage(
    val items: List<DownloadHistoryItem>,
    val hasMore: Boolean,
)

/**
 * 作者聚合过滤：点作者看其全部作品。
 * 有 sec_uid 时以 sec_uid 为准（同名不同人不会混进来），
 * 但模块记录常采不到 sec_uid——这类记录按作者名精确匹配补进来，
 * 否则同一作者在抖音内下的作品会在聚合视图里消失。
 * 无 sec_uid 时只按作者名精确匹配（不是搜索的子串匹配，
 * 标题里带作者名的别人的作品不会混进来）。
 */
data class AuthorFilter(val name: String, val secUid: String = "")

/** 作者聚合摘要，见 [HistoryRepository.authorSummary]。 */
data class AuthorSummary(
    val total: Int,
    val video: Int,
    val image: Int,
    val live: Int,
    val audio: Int,
    val latestDownloadTime: Long,
)

/** 条目是否属于该作者（纯函数，单测覆盖）。 */
internal fun matchesAuthor(item: DownloadHistoryItem, author: AuthorFilter): Boolean =
    if (author.secUid.isNotBlank()) {
        item.authorSecUid == author.secUid ||
            (item.authorSecUid.isBlank() && item.author == author.name)
    } else {
        author.name.isNotBlank() && item.author == author.name
    }

/**
 * 两源合并去重（纯函数，单测覆盖）：按 (contentId, source, kind) 去重，
 * 同键只留 downloadTime 较新的一条（并列时留文件多的一条），时间倒序。
 *
 * kind/source 必须进键：同一作品的视频 / 音频 / 封面是三份不同的文件，
 * App 下载与模块下载也是两条独立记录，旧键 (contentId, contentType)
 * 会让它们互相吃掉（App 音频/封面的 contentType 还是 VIDEO，与视频
 * 记录同键，只剩最新一条，文件还在历史却没了）。
 *
 * 不给 Room 加 source/kind 列做迁移：两者的事实源已经编码在 id 里
 * （`app-<cid>-<kind>` / `xposed-<cid>-<vid|img|aud|live>` /
 * `imported-<source>-<cid>-<kind>`），读回时由 [enrichStoredItem] /
 * [effectiveKind] / [effectiveSource] 推导，避免迁移风险与双写不一致。
 */
internal fun mergeHistory(
    local: List<DownloadHistoryItem>,
    remote: List<DownloadHistoryItem>,
): List<DownloadHistoryItem> =
    (local + remote)
        .groupBy { Triple(it.contentId, effectiveSource(it), effectiveKind(it)) }
        .values
        .mapNotNull { group ->
            group.maxWithOrNull(
                compareBy<DownloadHistoryItem> { it.downloadTime }
                    .thenBy { it.downloadedFiles.size }
            )
        }
        .sortedByDescending { it.downloadTime }

/** kind 归一：模块 id 后缀 vid/img/aud 与契约名 video/image/audio 对齐。 */
internal fun normalizeHistoryKind(raw: String): String = when (raw.lowercase()) {
    "vid", "video" -> "video"
    "img", "image" -> "image"
    "aud", "audio" -> "audio"
    "live" -> "live"
    "cover" -> "cover"
    else -> ""
}

/**
 * 条目的有效 kind：优先契约字段，其次 id 后缀，最后按 contentType 兜底。
 * Room 里没有 kind 列，App 记录读回时 kind 为空，全靠 id 后缀区分
 * 视频/音频/封面（见 MainViewModel 写历史时的稳定键）。
 */
internal fun effectiveKind(item: DownloadHistoryItem): String {
    normalizeHistoryKind(item.kind).takeIf { it.isNotEmpty() }?.let { return it }
    val suffix = item.id.substringBefore("#").substringAfterLast("-", "")
    normalizeHistoryKind(suffix).takeIf { it.isNotEmpty() }?.let { return it }
    return when (item.contentType) {
        ContentType.VIDEO -> "video"
        ContentType.IMAGE_COLLECTION -> "image"
        ContentType.AUDIO -> "audio"
        ContentType.LIVE -> "live"
    }
}

/**
 * 条目的有效 source：id 前缀是事实源（Room 读回的 source 恒为默认 app，
 * 导入的模块记录靠 `imported-xposed-` 前缀还原），其次契约字段。
 */
internal fun effectiveSource(item: DownloadHistoryItem): String = when {
    item.id.startsWith("xposed-") || item.id.startsWith("imported-xposed-") ->
        ModuleHistoryReader.SOURCE_XPOSED
    item.id.startsWith("app-") || item.id.startsWith("imported-app-") ->
        ModuleHistoryReader.SOURCE_APP
    item.source == ModuleHistoryReader.SOURCE_XPOSED ->
        ModuleHistoryReader.SOURCE_XPOSED
    else -> ModuleHistoryReader.SOURCE_APP
}

/**
 * Room 读回的条目补齐 source/kind（表里没这两列，见 [mergeHistory] 注释）。
 * 旧版导入的模块记录 id 是 `imported-<aid>-vid|img|aud|live`（当时
 * source 被丢弃），按模块后缀推断回 xposed；其余 imported 按 app。
 */
internal fun enrichStoredItem(item: DownloadHistoryItem): DownloadHistoryItem {
    val legacyImportedModule = item.id.startsWith("imported-") &&
        !item.id.startsWith("imported-app-") &&
        !item.id.startsWith("imported-xposed-") &&
        item.id.substringBefore("#").substringAfterLast("-", "") in
        setOf("vid", "img", "aud", "live")
    val source = if (legacyImportedModule) {
        ModuleHistoryReader.SOURCE_XPOSED
    } else {
        effectiveSource(item)
    }
    return item.copy(source = source, kind = effectiveKind(item))
}
