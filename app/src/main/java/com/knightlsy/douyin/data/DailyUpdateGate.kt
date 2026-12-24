package com.knightlsy.douyin.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 更新检查的结果传递 + 并发闸门。
 *
 * 2026-12-22 起：每次启动自动查（MainViewModel.init）；手动检查
 * （AboutScreen / SettingsScreen）查到新版本也经这里递结果。
 * ForceUpdateFlow 订阅 [pending] 决定要不要弹全屏强制更新页。
 * 用单例而不是给 ViewModel 加字段，是因为 ForceUpdateFlow 挂在
 * Activity 的 Compose 树里、拿不到 ViewModel 的状态流。
 *
 * 旧的「每日只查一次」闸门（shouldCheckToday / markChecked /
 * cacheResult / cachedResult / clearPending）已删除：grep 确认
 * 生产代码零调用，启动检查本来就是每次冷启动查一次，缓存结果
 * 还可能把已撤下的坏版本继续弹出来。类名保留是为兼容既有
 * 调用方（MainViewModel / AboutScreen / SettingsScreen /
 * ForceUpdateFlow），语义只剩结果传递与并发互斥。
 */
object DailyUpdateGate {

    /** 同一时刻只跑一次启动检查（比如重组重复触发 init 路径）。 */
    @Volatile
    private var checking = false

    private val _pending = MutableStateFlow<UpdateResult?>(null)

    /** 待弹的更新结果。非 null 表示有新版本要挡。 */
    val pending: StateFlow<UpdateResult?> = _pending.asStateFlow()

    /**
     * 抢占本次检查。短时间内重复触发会并发发好几个三线竞速请求，
     * 这里用内存标志挡一下，跨进程不必要 —— 只有 App 自己一个进程。
     */
    // check-then-set 必须原子：@Volatile 只保证可见，不防两个线程同时抢到
    @Synchronized
    fun tryAcquire(): Boolean {
        if (checking) return false
        checking = true
        return true
    }

    @Synchronized
    fun release() {
        checking = false
    }

    /** 有新版本：推给 ForceUpdateFlow 弹窗。 */
    fun publish(result: UpdateResult) {
        _pending.value = result
    }

    /** 弹窗已经消费掉这个结果，清空避免重组时重复弹。 */
    fun consume() {
        _pending.value = null
    }
}
