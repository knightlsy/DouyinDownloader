package com.knightlsy.douyin.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 模块（Xposed）下载记录的上报。
 *
 * 上传后台的记录原来只有一条来源：用户在 App 里粘贴分享链接解析。模块在抖音里
 * 点下载的那些，只落本地历史（SharedHistoryStore 的 JSONL），后台完全看不到 ——
 * 于是统计上永远分不出「分享下载」和「模块下载」。
 *
 * 这个类补上模块那条上报通道。
 *
 * 区分方式：**给 app_version 加后缀**，形如 `1.16.5 (xposed)`。设备型号保持原样，
 * 后台按版本号过滤就能把两种来源分开，也不会让机型字段变脏。
 */
object ModuleReporter {

    private const val TAG = "ModuleReporter"

    /** 版本号后缀，后台据此区分来源。改这个字符串等于改后台的过滤条件。 */
    private const val XPOSED_SUFFIX = " (xposed)"

    /**
     * 单线程。上报是网络请求，不能占用广播的 onReceive；顺序也不重要，
     * 但串行更省心，顺便避免用户连点下载时开一堆并发。
     */
    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "module-report").apply { isDaemon = true }
    }

    /**
     * 上报一条模块下载记录。
     *
     * 入参就是 history 广播里的那行 JSON（字段与 SharedHistoryStore 落盘的一致），
     * 在这里解析而不是让调用方拆好再传：Java 侧的 HistoryReceiver 只做搬运，
     * 少一层参数拼装就少一处出错的地方。
     *
     * 任何失败都只写本地日志，绝不影响下载和历史落盘 —— 上报是附加动作。
     */
    @JvmStatic
    fun report(context: Context?, jsonLine: String?) {
        if (context == null || jsonLine.isNullOrBlank()) {
            return
        }
        val app = context.applicationContext ?: return
        io.execute {
            try {
                val json = JSONObject(jsonLine)
                val contentId = json.optString("contentId")
                if (contentId.isEmpty()) {
                    // SharedHistoryStore 那边也会拦，到这里说明记录本身不完整
                    return@execute
                }
                val repo = CloudSyncRepository(app)
                val record = ParseRecord(
                    deviceId = repo.getDeviceId(),
                    // 机器型号保持干净
                    deviceModel = repo.getDeviceModel(),
                    deviceModelCode = repo.getDeviceModelCode(),
                    // 来源标记打在这里
                    appVersion = repo.getAppVersion() + XPOSED_SUFFIX,
                    appVersionCode = repo.getAppVersionCode(),
                    androidVersion = repo.getAndroidVersion(),
                    originalUrl = json.optString("originalUrl"),
                    contentId = contentId,
                    contentType = json.optString("contentType").ifEmpty { "VIDEO" },
                    title = json.optString("title"),
                    author = json.optString("author"),
                    coverUrl = json.optString("coverUrl")
                )
                val ok = runBlocking { repo.saveRecord(record) }
                LogStore.log("module", "模块下载记录上报${if (ok) "成功" else "失败"}：$contentId")
            } catch (error: Throwable) {
                // 版本号里带了括号和空格，后台字段若有格式校验会被拒 —— 那种情况
                // 只会走到这里，不影响任何本地功能，但值得留一条痕迹。
                Log.w(TAG, "模块下载记录上报异常", error)
                LogStore.w("module", "模块下载记录上报异常：${error.message}")
            }
        }
    }
}
