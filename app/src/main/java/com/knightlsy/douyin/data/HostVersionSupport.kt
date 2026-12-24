package com.knightlsy.douyin.data

import android.content.Context
import com.zz.douyin.HostVersionProfile

/**
 * 当前抖音版本是否受支持（设置页/主页展示用）。
 * 支持范围与注入档案同源：[HostVersionProfile] 一张表，UI 不另维护名单。
 * 读不到抖音版本时 known=false，展示「抖音版本未知」，不崩。
 */
data class HostVersionSupport(
    val versionName: String?,
    val versionCode: Long,
    val known: Boolean,
    val supported: Boolean,
) {
    /** 如「抖音 41.7.0 · 受支持」/「抖音 41.8.0 · 不支持」/「抖音版本未知」。 */
    val displayLine: String
        get() = when {
            !known -> "抖音版本未知"
            else -> "抖音 ${versionName ?: versionCode} · ${if (supported) "受支持" else "不支持"}"
        }

    companion object {
        fun read(context: Context): HostVersionSupport {
            val info = HostVersionProfile.readHostVersion(context)
            return HostVersionSupport(
                versionName = info.versionName,
                versionCode = info.versionCode,
                known = info.known(),
                supported = info.supported(),
            )
        }

        /** 当前支持的版本展示串，如「41.6.0、41.7.0」。 */
        val supportedVersionNames: String
            get() = HostVersionProfile.supportedVersionNames()
    }
}
