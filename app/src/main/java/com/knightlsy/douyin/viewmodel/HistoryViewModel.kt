package com.knightlsy.douyin.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.HistoryRepository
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

    /** 首屏加载中（区分「加载中」和「真空历史」，避免首帧假空态）。 */
    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /** 是否有任何历史（不受搜索过滤影响），决定搜索框/清空按钮显隐。 */
    private val _hasAny = MutableStateFlow(false)
    val hasAny: StateFlow<Boolean> = _hasAny.asStateFlow()

    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    /** 当前搜索词（页面输入框的初始值从这里取，切 Tab 回来不丢）。 */
    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** 当前类型过滤，null = 全部。 */
    private val _typeFilter = MutableStateFlow<ContentType?>(null)
    val typeFilter: StateFlow<ContentType?> = _typeFilter.asStateFlow()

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
        loadJob?.cancel()
        loadingMore = false
        val query = _query.value
        val type = _typeFilter.value
        val showLoading = !hasLoadedOnce
        val limit = maxOf(PAGE_SIZE, _items.value.size)
        loadJob = viewModelScope.launch {
            if (showLoading) _isLoading.value = true
            try {
                val (page, any) = withContext(Dispatchers.IO) {
                    repository.invalidateModuleCache()
                    repository.getPage(query, type, limit, 0) to repository.hasAny()
                }
                // 过滤条件中途变了，这页结果作废（新条件已另起一查）
                if (query != _query.value || type != _typeFilter.value) return@launch
                _items.value = page.items
                _hasMore.value = page.hasMore
                _hasAny.value = any
                _totalFiltered.value = if (page.hasMore) null else page.items.size
                nextOffset = limit
                hasLoadedOnce = true
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (showLoading) _isLoading.value = false
            }
        }
    }

    /** 搜索词/类型变化：从第一页按新条件查（不失效模块缓存，翻页共用）。 */
    fun setFilter(newQuery: String, newType: ContentType?) {
        if (newQuery == _query.value && newType == _typeFilter.value) return
        _query.value = newQuery
        _typeFilter.value = newType
        // 过滤变了，旧的全选结果/收集任务全部作废
        selectAllJob?.cancel()
        _isSelectingAll.value = false
        _allSelected.value = false
        _selectedIds.value = emptySet()
        _totalFiltered.value = null
        loadJob?.cancel()
        loadingMore = false
        loadJob = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    repository.getPage(newQuery, newType, PAGE_SIZE, 0)
                }
                if (newQuery != _query.value || newType != _typeFilter.value) return@launch
                _items.value = page.items
                _hasMore.value = page.hasMore
                _totalFiltered.value = if (page.hasMore) null else page.items.size
                nextOffset = PAGE_SIZE
                // 若首屏加载被这次过滤取消，isLoading 还挂着 true，这里一并撤掉
                _isLoading.value = false
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    /** 滚动接近底部时取下一页，追加到现有列表（按 id 去重防错位重复）。 */
    fun loadMore() {
        if (loadingMore || !_hasMore.value || _isLoading.value) return
        loadingMore = true
        val offset = nextOffset
        val query = _query.value
        val type = _typeFilter.value
        loadJob = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    repository.getPage(query, type, PAGE_SIZE, offset)
                }
                if (query != _query.value || type != _typeFilter.value) return@launch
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
            } finally {
                loadingMore = false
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
        // 手动增减后不再是「全选」状态，按钮文案回到「全选」
        _allSelected.value = false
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
        val query = _query.value
        val type = _typeFilter.value
        _isSelectingAll.value = true
        selectAllJob = viewModelScope.launch {
            try {
                val ids = withContext(Dispatchers.IO) {
                    val collected = LinkedHashSet<String>()
                    var offset = 0
                    while (true) {
                        val page = repository.getPage(query, type, SELECT_ALL_PAGE_SIZE, offset)
                        if (page.items.isEmpty()) break
                        page.items.forEach { collected.add(it.id) }
                        if (!page.hasMore) break
                        offset += SELECT_ALL_PAGE_SIZE
                    }
                    collected
                }
                // 收集期间过滤变了/退出了选择模式，结果作废
                if (query != _query.value || type != _typeFilter.value || !_isSelectMode.value) {
                    return@launch
                }
                _selectedIds.value = ids
                _totalFiltered.value = ids.size
                _allSelected.value = true
            } catch (e: CancellationException) {
                throw e
            } finally {
                _isSelectingAll.value = false
            }
        }
    }

    fun deleteSelected() {
        val ids = _selectedIds.value
        if (ids.isEmpty()) return
        // 先原地移除 + 退出选择模式，界面立刻是删除后的样子；
        // 不等 IO 删完再整页重载（旧行为：停在选择模式、列表回顶部）。
        val loadedCount = _items.value.size
        _items.value = _items.value.filter { it.id !in ids }
        _totalFiltered.value = _totalFiltered.value?.let { (it - ids.size).coerceAtLeast(0) }
        exitSelectMode()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { repository.delete(ids) }
                // 按删除前已加载的条数重新取一页补齐（后面的记录顶上来），
                // 不置加载态，滚动位置尽量保留。
                refreshKeepingCount(loadedCount)
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun clearAll() {
        exitSelectMode()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { repository.clear() }
                _items.value = emptyList()
                _hasMore.value = false
                _hasAny.value = false
                _totalFiltered.value = 0
                nextOffset = PAGE_SIZE
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    /** 删除后按原已加载条数补齐一页（至少一页），不触发首屏加载态。 */
    private suspend fun refreshKeepingCount(loadedCount: Int) {
        val query = _query.value
        val type = _typeFilter.value
        val limit = maxOf(PAGE_SIZE, loadedCount)
        val (page, any) = withContext(Dispatchers.IO) {
            repository.getPage(query, type, limit, 0) to repository.hasAny()
        }
        if (query != _query.value || type != _typeFilter.value) return
        _items.value = page.items
        _hasMore.value = page.hasMore
        _hasAny.value = any
        if (!page.hasMore) _totalFiltered.value = page.items.size
        nextOffset = limit
    }

    private companion object {
        const val PAGE_SIZE = 100

        /** 全选收集 id 时的页大小：比列表页大，减少往返；只收 id 不进列表。 */
        const val SELECT_ALL_PAGE_SIZE = 500
    }
}
