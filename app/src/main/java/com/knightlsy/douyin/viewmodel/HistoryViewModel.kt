package com.knightlsy.douyin.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.knightlsy.douyin.data.AuthorFilter
import com.knightlsy.douyin.data.AuthorSummary
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.HistoryRepository
import com.knightlsy.douyin.data.LogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 历史页状态：分页加载 + 搜索/类型过滤下推到数据层。
 *
 * 原来 loadHistory 一次把全部历史（Room 全表 + JSONL 全量解析）拉进内存，
 * 页面层再热读一遍、又调一次 loadHistory，进页面等于全量读三遍。
 * 现在每页 [PAGE_SIZE] 条，滚动到底再取下一页；搜索词/类型变化时
 * 从第一页重新查，过滤在 Repository 完成，仍覆盖全部历史。
 *
 * 「全选」按当前过滤条件在数据层取全部匹配 id（分页循环收集），
 * 不是只选已加载页 —— 否则 500 条滚两页全选删除以为删光、其实只删 200。
 * 删除确认弹窗因此能带真实总数。代价：历史极多时全选要多读几页，
 * 但只收集 id、不把条目塞进列表，且有 [isSelectingAll] 状态提示。
 *
 * 搜索词/类型过滤也放这里（而不是页面 remember）：切 Tab 页面重组时
 * 状态不丢，也不会整页重载转圈。
 */
class HistoryViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = HistoryRepository(application)

    private val _items = MutableStateFlow<List<DownloadHistoryItem>>(emptyList())
    val items: StateFlow<List<DownloadHistoryItem>> = _items.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedIds: StateFlow<Set<String>> = _selectedIds.asStateFlow()

    private val _isSelectMode = MutableStateFlow(false)
    val isSelectMode: StateFlow<Boolean> = _isSelectMode.asStateFlow()

    /**
     * 加载/删除失败的人话提示，null = 无错误。各操作 catch 统一写入
     * （同时记 LogStore），界面在列表上方展示一行；下一次操作开始时清掉，
     * 不留过期错误。首屏加载失败另有 [_loadError] 错误态+重试。
     */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** 首屏加载中（区分「加载中」和「真空历史」，避免首帧假空态）。 */
    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /** 是否有任何历史（不受搜索过滤影响），决定搜索框/清空按钮显隐。 */
    private val _hasAny = MutableStateFlow(false)
    val hasAny: StateFlow<Boolean> = _hasAny.asStateFlow()

    /**
     * 全部历史总数（不受搜索/类型过滤影响），大标题下「共 N 个」与
     * 清空确认的条数用。null = 还没读到。Repository 没有 count 接口，
     * loadHistory 时用 getAll().size 取（合并结果有缓存，代价一次合并）；
     * 删除/清空成功后按结果条数增减，不再全量重读。
     */
    private val _totalCount = MutableStateFlow<Int?>(null)
    val totalCount: StateFlow<Int?> = _totalCount.asStateFlow()

    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    /** 下一页加载中（列表尾部 loading 指示用，区别于首屏 [isLoading]）。 */
    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    /** 当前搜索词（页面输入框的初始值从这里取，切 Tab 回来不丢）。 */
    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** 当前类型过滤，null = 全部。 */
    private val _typeFilter = MutableStateFlow<ContentType?>(null)
    val typeFilter: StateFlow<ContentType?> = _typeFilter.asStateFlow()

    /**
     * 作者聚合过滤（点作者看其全部作品），null = 不按作者过滤。
     * 与搜索词/类型可叠加；点作者时清搜索词，避免旧搜索词把
     * 该作者作品再筛掉一半还看不出原因。
     */
    private val _authorFilter = MutableStateFlow<AuthorFilter?>(null)
    val authorFilter: StateFlow<AuthorFilter?> = _authorFilter.asStateFlow()

    /** 当前作者的聚合摘要（总数/类型分布），无作者过滤时为 null。 */
    private val _authorSummary = MutableStateFlow<AuthorSummary?>(null)
    val authorSummary: StateFlow<AuthorSummary?> = _authorSummary.asStateFlow()

    /**
     * 当前过滤条件下的真实总数。null = 还不知道（还有下一页没取完）；
     * 取到最后一页或全选收集完时才有确切数字，界面据此显示「已选 N/M」。
     */
    private val _totalFiltered = MutableStateFlow<Int?>(null)
    val totalFiltered: StateFlow<Int?> = _totalFiltered.asStateFlow()

    /** 是否已按当前过滤条件全选（决定按钮文案 全选/取消全选）。 */
    private val _allSelected = MutableStateFlow(false)
    val allSelected: StateFlow<Boolean> = _allSelected.asStateFlow()

    /** 全选收集 id 进行中（历史多时要读几页，给界面一个进行态）。 */
    private val _isSelectingAll = MutableStateFlow(false)
    val isSelectingAll: StateFlow<Boolean> = _isSelectingAll.asStateFlow()

    /** 加载失败的人话提示（条目 19：以前 IO 异常直接闪退/静默）。null = 无错误。 */
    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    /** 一次性结果提示（删除成功/失败等），UI 弹 Toast 后调 clearMessage。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun clearMessage() {
        _message.value = null
    }

    /** 是否已成功加载过一次：之后进页面静默刷新，不再整页转圈。 */
    private var hasLoadedOnce: Boolean = false
    private var nextOffset: Int = 0
    private var loadJob: Job? = null
    private var selectAllJob: Job? = null
    private var loadingMore: Boolean = false

    /**
     * 进页面刷新：失效模块缓存重新读。
     * 首屏置加载态区分真空；之后（切 Tab 回来）静默刷新并按已加载条数补齐，
     * 不整页转圈、不丢滚动位置、搜索/过滤状态保留。
     */
    fun loadHistory() {
        _error.value = null
        loadJob?.cancel()
        loadingMore = false
        _isLoadingMore.value = false
        val query = _query.value
        val type = _typeFilter.value
        val author = _authorFilter.value
        val showLoading = !hasLoadedOnce
        val limit = maxOf(PAGE_SIZE, _items.value.size)
        loadJob = viewModelScope.launch {
            if (showLoading) _isLoading.value = true
            try {
                val (page, any, total) = withContext(Dispatchers.IO) {
                    repository.invalidateModuleCache()
                    Triple(
                        repository.getPage(query, type, limit, 0, author),
                        repository.hasAny(),
                        repository.getAll().size,
                    )
                }
                // 过滤条件中途变了，这页结果作废（新条件已另起一查）
                if (query != _query.value || type != _typeFilter.value ||
                    author != _authorFilter.value) return@launch
                _items.value = page.items
                _hasMore.value = page.hasMore
                _hasAny.value = any
                _totalCount.value = total
                if (author != null) {
                    _authorSummary.value = withContext(Dispatchers.IO) {
                        repository.authorSummary(author)
                    }
                }
                _totalFiltered.value = if (page.hasMore) null else page.items.size
                nextOffset = limit
                hasLoadedOnce = true
                _loadError.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 加载失败给错误态+重试入口，不闪退也不假装空历史；同时记日志+error 行
                LogStore.w("history", "历史操作失败: ${e.message}")
                _error.value = "历史读取失败，请稍后重试"
                _loadError.value = "历史加载失败，点重试再试一次"
                if (_items.value.isNotEmpty()) {
                    _message.value = "历史刷新失败，显示的是上次的内容"
                }
            } finally {
                if (showLoading) _isLoading.value = false
            }
        }
    }

    /** 搜索词/类型变化：从第一页按新条件查（不失效模块缓存，翻页共用）。 */
    fun setFilter(newQuery: String, newType: ContentType?) {
        if (newQuery == _query.value && newType == _typeFilter.value) return
        reloadFirstPage(newQuery, newType)
    }

    /** 过滤条件已写入状态后，从第一页重查（setFilter/作者聚合共用）。 */
    private fun reloadFirstPage(newQuery: String, newType: ContentType?) {
        _error.value = null
        _query.value = newQuery
        _typeFilter.value = newType
        // 搜索与多选互斥：过滤变了就退出多选（界面多选期间已禁用
        // 搜索/chips，这里兜底其它入口），不留「多选开着、选中被
        // 静默清掉」的打架状态。旧全选结果/收集任务一并作废。
        if (_isSelectMode.value) exitSelectMode()
        selectAllJob?.cancel()
        _isSelectingAll.value = false
        _allSelected.value = false
        _selectedIds.value = emptySet()
        _totalFiltered.value = null
        loadJob?.cancel()
        loadingMore = false
        _isLoadingMore.value = false
        val author = _authorFilter.value
        loadJob = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    repository.getPage(newQuery, newType, PAGE_SIZE, 0, author)
                }
                if (newQuery != _query.value || newType != _typeFilter.value ||
                    author != _authorFilter.value) return@launch
                _items.value = page.items
                _hasMore.value = page.hasMore
                _totalFiltered.value = if (page.hasMore) null else page.items.size
                nextOffset = PAGE_SIZE
                // 若首屏加载被这次过滤取消，isLoading 还挂着 true，这里一并撤掉
                _isLoading.value = false
                _loadError.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogStore.w("history", "历史操作失败: ${e.message}")
                _error.value = "历史读取失败，请稍后重试"
                _isLoading.value = false
                _loadError.value = "历史加载失败，点重试再试一次"
            }
        }
    }

    /**
     * 点作者进入聚合视图：清搜索词、保留类型过滤，按作者精确过滤
     * 重新查第一页，并取聚合摘要给头部。传 null 退出聚合。
     */
    fun setAuthorFilter(author: AuthorFilter?) {
        if (author == _authorFilter.value && _query.value.isEmpty()) return
        _authorFilter.value = author
        _authorSummary.value = null
        reloadFirstPage("", _typeFilter.value)
        if (author != null) {
            viewModelScope.launch {
                val summary = withContext(Dispatchers.IO) {
                    repository.authorSummary(author)
                }
                if (_authorFilter.value == author) _authorSummary.value = summary
            }
        }
    }

    /** 清除搜索、类型与作者聚合，回到全部历史。 */
    fun clearFilters() {
        _authorFilter.value = null
        _authorSummary.value = null
        reloadFirstPage("", null)
    }

    /** 滚动接近底部时取下一页，追加到现有列表（按 id 去重防错位重复）。 */
    fun loadMore() {
        if (loadingMore || !_hasMore.value || _isLoading.value) return
        _error.value = null
        loadingMore = true
        _isLoadingMore.value = true
        val offset = nextOffset
        val query = _query.value
        val type = _typeFilter.value
        val author = _authorFilter.value
        loadJob = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    repository.getPage(query, type, PAGE_SIZE, offset, author)
                }
                if (query != _query.value || type != _typeFilter.value ||
                    author != _authorFilter.value) return@launch
                if (page.items.isEmpty()) {
                    _hasMore.value = false
                    _totalFiltered.value = _items.value.size
                } else {
                    val known = _items.value.mapTo(HashSet()) { it.id }
                    _items.value = _items.value + page.items.filter { it.id !in known }
                    _hasMore.value = page.hasMore
                    if (!page.hasMore) _totalFiltered.value = _items.value.size
                    nextOffset = offset + PAGE_SIZE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogStore.w("history", "历史操作失败: ${e.message}")
                _error.value = "加载更多失败，稍后再试"
                _message.value = "加载更多失败，稍后再试"
            } finally {
                loadingMore = false
        _isLoadingMore.value = false
            }
        }
    }

    /**
     * 显式进入选择模式。原来是 toggleSelectMode 翻转式 API：
     * 「重新解析」回调里无条件调一次，本意退出、实际把选择模式打开了。
     * enter/exit 拆开后每个调用点意图明确，不会再踩。
     */
    fun enterSelectMode() {
        _isSelectMode.value = true
    }

    fun exitSelectMode() {
        selectAllJob?.cancel()
        _isSelectingAll.value = false
        _isSelectMode.value = false
        _selectedIds.value = emptySet()
        _allSelected.value = false
    }

    fun toggleSelect(id: String) {
        _selectedIds.value = if (id in _selectedIds.value) _selectedIds.value - id
        else _selectedIds.value + id
        // 全选态按真实总数重算：手动勾满也算全选（按钮变「取消全选」），
        // 总数未知（还有下一页）时保守为非全选
        val total = _totalFiltered.value
        _allSelected.value = total != null && total > 0 &&
            _selectedIds.value.size == total
    }

    /**
     * 全选/取消全选。全选按当前过滤条件分页收集全部匹配 id，
     * 收集完 [totalFiltered] 也是真实总数，删除确认带得上确切条数。
     */
    fun toggleSelectAll() {
        if (_isSelectingAll.value) return
        if (_allSelected.value) {
            _selectedIds.value = emptySet()
            _allSelected.value = false
            return
        }
        _error.value = null
        val query = _query.value
        val type = _typeFilter.value
        val author = _authorFilter.value
        _isSelectingAll.value = true
        selectAllJob = viewModelScope.launch {
            try {
                val ids = withContext(Dispatchers.IO) {
                    val collected = LinkedHashSet<String>()
                    var offset = 0
                    while (true) {
                        val page = repository.getPage(query, type, SELECT_ALL_PAGE_SIZE, offset, author)
                        if (page.items.isEmpty()) break
                        page.items.forEach { collected.add(it.id) }
                        if (!page.hasMore) break
                        offset += SELECT_ALL_PAGE_SIZE
                    }
                    collected
                }
                // 收集期间过滤变了/退出了选择模式，结果作废
                if (query != _query.value || type != _typeFilter.value ||
                    author != _authorFilter.value || !_isSelectMode.value) {
                    return@launch
                }
                _selectedIds.value = ids
                _totalFiltered.value = ids.size
                _allSelected.value = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogStore.w("history", "历史操作失败: ${e.message}")
                _error.value = "全选失败，稍后再试"
                _message.value = "全选失败，稍后再试"
            } finally {
                _isSelectingAll.value = false
            }
        }
    }

    /**
     * 删除选中记录。界面先乐观移除，IO 结果回来才算数（条目 19）：
     * 成功才提示已删除；失败回滚列表/选中/总数并提示，不再先报成功。
     * [deleteFiles] 为 true 时同时删本地文件（条目 29，默认不删由 UI 保证）。
     */
    fun deleteSelected(deleteFiles: Boolean = false) {
        deleteItems(_selectedIds.value, deleteFiles, exitSelect = true)
    }

    /** 详情面板删单条：不进/不出选择模式，其余语义同 [deleteSelected]。 */
    fun deleteOne(id: String, deleteFiles: Boolean = false) {
        deleteItems(setOf(id), deleteFiles, exitSelect = false)
    }

    private fun deleteItems(ids: Set<String>, deleteFiles: Boolean, exitSelect: Boolean) {
        if (ids.isEmpty()) return
        _error.value = null
        // 删除前取消在途加载，避免旧页结果把删掉的记录带回来
        loadJob?.cancel()
        selectAllJob?.cancel()
        _isSelectingAll.value = false
        val snapshotItems = _items.value
        val snapshotTotal = _totalFiltered.value
        val loadedCount = snapshotItems.size
        _items.value = snapshotItems.filter { it.id !in ids }
        _totalFiltered.value = snapshotTotal?.let { (it - ids.size).coerceAtLeast(0) }
        if (exitSelect) exitSelectMode()
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    repository.delete(ids, deleteFiles)
                }
                _totalCount.value = _totalCount.value?.let {
                    (it - result.records).coerceAtLeast(0)
                }
                if (_totalCount.value == 0) _hasAny.value = false
                _message.value = buildString {
                    append("已删除 ${result.records} 条记录")
                    if (deleteFiles) {
                        append("，文件删掉 ${result.filesDeleted} 个")
                        if (result.filesFailed > 0) {
                            append("，${result.filesFailed} 个文件没删掉（可能已被删除或无权删除）")
                        }
                    }
                }
                // 按删除前已加载的条数重新取一页补齐（后面的记录顶上来），
                // 不置加载态，滚动位置尽量保留。补齐失败不回滚——记录已经真删了。
                try {
                    refreshKeepingCount(loadedCount)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogStore.w("history", "删除后刷新失败: ${e.message}")
                    _error.value = "历史刷新失败，点重试再试一次"
                    _loadError.value = "历史刷新失败，点重试再试一次"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogStore.w("history", "历史操作失败: ${e.message}")
                // 回滚：记录还在，界面恢复删除前的样子并明说失败
                _items.value = snapshotItems
                _totalFiltered.value = snapshotTotal
                _error.value = "删除失败，记录还在，稍后再试"
                _message.value = "删除失败，记录还在，稍后再试"
            }
        }
    }

    /** 清空全部记录，语义同 [deleteSelected]（IO 结果为准、失败回滚）。 */
    fun clearAll(deleteFiles: Boolean = false) {
        _error.value = null
        loadJob?.cancel()
        selectAllJob?.cancel()
        _isSelectingAll.value = false
        val snapshotItems = _items.value
        val snapshotHasAny = _hasAny.value
        val snapshotHasMore = _hasMore.value
        val snapshotTotal = _totalFiltered.value
        exitSelectMode()
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { repository.clear(deleteFiles) }
                _items.value = emptyList()
                _hasMore.value = false
                _hasAny.value = false
                _totalCount.value = 0
                _totalFiltered.value = 0
                nextOffset = PAGE_SIZE
                _message.value = buildString {
                    append("已清空 ${result.records} 条记录")
                    if (deleteFiles) {
                        append("，文件删掉 ${result.filesDeleted} 个")
                        if (result.filesFailed > 0) {
                            append("，${result.filesFailed} 个文件没删掉（可能已被删除或无权删除）")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogStore.w("history", "历史操作失败: ${e.message}")
                // 回滚：记录还在，界面恢复清空前的样子并明说失败
                _items.value = snapshotItems
                _hasAny.value = snapshotHasAny
                _hasMore.value = snapshotHasMore
                _totalFiltered.value = snapshotTotal
                _error.value = "清空失败，记录还在，稍后再试"
                _message.value = "清空失败，记录还在，稍后再试"
            }
        }
    }

    /** 删除后按原已加载条数补齐一页（至少一页），不触发首屏加载态。 */
    private suspend fun refreshKeepingCount(loadedCount: Int) {
        val query = _query.value
        val type = _typeFilter.value
        val author = _authorFilter.value
        val limit = maxOf(PAGE_SIZE, loadedCount)
        val (page, any) = withContext(Dispatchers.IO) {
            repository.getPage(query, type, limit, 0, author) to repository.hasAny()
        }
        if (query != _query.value || type != _typeFilter.value ||
            author != _authorFilter.value) return
        _items.value = page.items
        _hasMore.value = page.hasMore
        _hasAny.value = any
        if (!page.hasMore) _totalFiltered.value = page.items.size
        nextOffset = limit
        // 删除后聚合头部计数同步刷新，不留旧总数
        if (author != null) {
            _authorSummary.value = withContext(Dispatchers.IO) {
                repository.authorSummary(author)
            }
        }
    }

    private companion object {
        const val PAGE_SIZE = 100

        /** 全选收集 id 时的页大小：比列表页大，减少往返；只收 id 不进列表。 */
        const val SELECT_ALL_PAGE_SIZE = 500
    }
}
