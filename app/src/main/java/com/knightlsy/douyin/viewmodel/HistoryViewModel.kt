package com.knightlsy.douyin.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.HistoryRepository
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
 * 注意「全选」只选已加载的条目 —— 没翻到的页不在内存里，
 * 这是分页的必然结果，界面文案沿用「全选」不另作说明。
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

    private var query: String = ""
    private var typeFilter: ContentType? = null
    private var nextOffset: Int = 0
    private var loadJob: Job? = null
    private var loadingMore: Boolean = false

    /** 进页面/删除/清空后刷新：失效模块缓存，从第一页重新读。 */
    fun loadHistory() {
        loadJob?.cancel()
        loadingMore = false
        loadJob = viewModelScope.launch {
            _isLoading.value = true
            val (page, any) = withContext(Dispatchers.IO) {
                repository.invalidateModuleCache()
                repository.getPage(query, typeFilter, PAGE_SIZE, 0) to repository.hasAny()
            }
            _items.value = page.items
            _hasMore.value = page.hasMore
            _hasAny.value = any
            nextOffset = PAGE_SIZE
            _isLoading.value = false
        }
    }

    /** 搜索词/类型变化：从第一页按新条件查（不失效模块缓存，翻页共用）。 */
    fun setFilter(newQuery: String, newType: ContentType?) {
        if (newQuery == query && newType == typeFilter) return
        query = newQuery
        typeFilter = newType
        loadJob?.cancel()
        loadingMore = false
        loadJob = viewModelScope.launch {
            val page = withContext(Dispatchers.IO) {
                repository.getPage(query, typeFilter, PAGE_SIZE, 0)
            }
            _items.value = page.items
            _hasMore.value = page.hasMore
            nextOffset = PAGE_SIZE
            // 若首屏加载被这次过滤取消，isLoading 还挂着 true，这里一并撤掉
            _isLoading.value = false
        }
    }

    /** 滚动接近底部时取下一页，追加到现有列表（按 id 去重防错位重复）。 */
    fun loadMore() {
        if (loadingMore || !_hasMore.value || _isLoading.value) return
        loadingMore = true
        val offset = nextOffset
        loadJob = viewModelScope.launch {
            val page = withContext(Dispatchers.IO) {
                repository.getPage(query, typeFilter, PAGE_SIZE, offset)
            }
            if (page.items.isEmpty()) {
                _hasMore.value = false
            } else {
                val known = _items.value.mapTo(HashSet()) { it.id }
                _items.value = _items.value + page.items.filter { it.id !in known }
                _hasMore.value = page.hasMore
                nextOffset = offset + PAGE_SIZE
            }
            loadingMore = false
        }
    }

    fun toggleSelectMode() {
        _isSelectMode.value = !_isSelectMode.value
        if (!_isSelectMode.value) _selectedIds.value = emptySet()
    }

    fun toggleSelect(id: String) {
        _selectedIds.value = if (id in _selectedIds.value) _selectedIds.value - id
        else _selectedIds.value + id
    }

    fun toggleSelectAll() {
        val allIds = _items.value.map { it.id }.toSet()
        _selectedIds.value = if (_selectedIds.value == allIds) emptySet() else allIds
    }

    fun deleteSelected() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repository.delete(_selectedIds.value) }
            _selectedIds.value = emptySet()
            loadHistory()
        }
    }

    fun clearAll() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repository.clear() }
            loadHistory()
        }
    }

    private companion object {
        const val PAGE_SIZE = 100
    }
}
