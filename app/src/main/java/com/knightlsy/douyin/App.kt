package com.knightlsy.douyin

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.decode.VideoFrameDecoder
import com.knightlsy.douyin.data.LogStore
import com.zz.douyin.XposedServiceBridge

class App : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        LogStore.init(this)
        // 绑定 LSPosed 服务。设置页里那些开关必须通过它写远程偏好，
        // 直接写 SharedPreferences 是另一套存储，hook 侧读不到。
        XposedServiceBridge.attach(this)
        // 补发积压的模块下载上报（outbox，审查条目 39）
        com.knightlsy.douyin.data.ModuleReporter.flush(this)
        // 补发积压的入口失效上报（outbox，指纹去重在 Reporter 内）
        com.knightlsy.douyin.data.EntryFailureReporter.flush(this)
    }
    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizePercent(0.02)
                    .build()
            }
            // coil-video 已引入但此前没注册解码器：历史封面回退到视频文件时抽不了帧
            .components { add(VideoFrameDecoder.Factory()) }
            .crossfade(true)
            .build()
    }
}
