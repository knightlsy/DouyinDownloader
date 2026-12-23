package com.knightlsy.douyin.ui.theme

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 背景光晕配置：深浅各一套颜色（1–4 色），共用一个速度（0 = 静止，1 = 默认）。 */
data class AuroraConfig(
    val lightColors: List<Color> = DefaultLight,
    val darkColors: List<Color> = DefaultDark,
    val speed: Float = 1f,
) {
    companion object {
        val DefaultLight = listOf(Color(0xFFFFC49B), Color(0xFFA8D4F5), Color(0xFFB5ECD2))
        val DefaultDark = listOf(Color(0xFFE85D04), Color(0xFF1D4ED8), Color(0xFF059669))
    }
}

/**
 * 光晕配置存储。单例 StateFlow：设置页改、Theme 读，改动即时预览，
 * 不经 ViewModel 转手。持久化在 theme_prefs。
 */
object AuroraStore {
    private val _config = MutableStateFlow(AuroraConfig())
    val config: StateFlow<AuroraConfig> = _config.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.getSharedPreferences("theme_prefs", Context.MODE_PRIVATE)
        prefs = p
        // 旧版自定义背景/壁纸残留：清键 + 删私有目录背景图，回落光晕
        p.edit()
            .remove("wallpaper_mood")
            .remove("accent_from_wallpaper")
            .remove("custom_backdrop_path")
            .apply()
        runCatching {
            File(context.filesDir, "backdrop").deleteRecursively()
            context.filesDir.listFiles()?.filter {
                it.name.startsWith("custom_backdrop") || it.name.startsWith("backdrop")
            }?.forEach { it.delete() }
        }
        _config.value = AuroraConfig(
            lightColors = parse(p.getString("aurora_light", null), AuroraConfig.DefaultLight),
            darkColors = parse(p.getString("aurora_dark", null), AuroraConfig.DefaultDark),
            speed = p.getFloat("aurora_speed", 1f)
                .takeIf { it.isFinite() }?.coerceIn(0f, 2.5f) ?: 1f,
        )
    }

    private fun parse(raw: String?, fallback: List<Color>): List<Color> {
        val colors = raw?.split(",")?.mapNotNull {
            // alpha 强制不透明：存了 00xxxxxx 时光晕会整团消失
            it.trim().toLongOrNull(16)?.let { v -> Color(v.toInt()).copy(alpha = 1f) }
        }?.take(4).orEmpty()
        return if (colors.isEmpty()) fallback else colors
    }

    private fun save() {
        val c = _config.value
        prefs?.edit()
            ?.putString("aurora_light", c.lightColors.joinToString(",") { "%08X".format(it.toArgb()) })
            ?.putString("aurora_dark", c.darkColors.joinToString(",") { "%08X".format(it.toArgb()) })
            ?.putFloat("aurora_speed", c.speed)
            ?.apply()
    }

    fun update(transform: (AuroraConfig) -> AuroraConfig) {
        _config.value = transform(_config.value)
        save()
    }

    fun reset() {
        _config.value = AuroraConfig()
        save()
    }
}
