package com.knightlsy.douyin.data

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.abs
import kotlin.math.max

/**
 * 从桌面壁纸提取「氛围底图」与「约束后的强调色」。
 *
 * ## 两条约束（都是踩过坑总结的）
 *
 * **① 强调色不直接用壁纸主色，而是约束在橙色家族内**
 * 如果直接拿壁纸主色当 accent，冷色壁纸会把「解析」「下载」这些主按钮变成蓝紫，
 * 品牌识别彻底丢失。所以只允许色相偏离基准橙 ±25°，明度和饱和度锁定。
 * 效果是：暖壁纸让橙更暖，冷壁纸让橙偏琥珀，但不会失控成别的颜色。
 *
 * **② 壁纸缩到 48×48 再拉伸，不追求真模糊**
 * 原图 4800×3200 直接模糊会 OOM；用 RenderEffect 需要 API 31，而 minSdk 是 26。
 * 缩到 48×48 后拉伸到全屏，视觉上等效于重度模糊，且零额外开销、全版本一致。
 *
 * ## 缓存
 * 壁纸只在 `onResume` 比对壁纸 ID，变了才重算。一次计算约 2-5ms（48×48 像素）。
 */
object WallpaperTint {

    /** 采样边长。48 足够提取色相，又能让拉伸后完全看不出像素格。 */
    private const val SAMPLE = 48

    /** 基准橙 #FF7A3A 的色相（HSL 角度）。 */
    private const val BASE_HUE = 20f

    /** 允许的最大色相偏移。超过这个范围就不是「橙色家族」了。 */
    private const val MAX_SHIFT = 25f

    /** 锁定的饱和度与明度 —— 保证 accent 在深底上的对比度始终达标。 */
    private const val LOCKED_SAT = 0.88f
    private const val LOCKED_LIGHT = 0.61f

    data class Result(
        /** 约束后的强调色。壁纸不可读时为 null，调用方应回退到 [BgAccent]。 */
        val accent: Color?,
        /** 壁纸缩略图，供背景层拉伸铺满。不可读时为 null。 */
        val backdrop: ImageBitmap?,
        /**
         * 人话诊断。壁纸功能「开了但没效果」曾有相当一部分是 ROM 拒绝读取壁纸，
         * 而这里 runCatching 把一切吞成 null —— 界面上毫无反馈，用户以为功能是假的。
         * 现在失败原因会带到设置页显示出来。
         */
        val diag: String = "",
    )

    @Volatile private var cachedId = Int.MIN_VALUE
    @Volatile private var cached: Result? = null

    /**
     * 取当前壁纸的氛围与强调色。壁纸未变时命中缓存。
     *
     * 任何时候都不抛异常 —— 壁纸读取在部分 ROM 上会失败（权限或 OEM 限制），
     * 失败就返回 null，调用方回退到默认橙色与纯色底，界不能因此崩掉。
     */
    fun get(context: Context): Result {
        // 唯一数据源：用户从相册自选的图。
        //
        // 原先还有一条「读系统壁纸」的路径，已整条删除。原因是它在国产 ROM 上
        // 基本不可用（WallpaperManager.drawable 对第三方应用返回 null），
        // 而且它是不可控的 —— 用户换了壁纸，App 的配色和背景就跟着变，
        // 一屏出现过多种强调色，与「每屏最多一处强调」的纪律冲突。
        // 手动选图是可控的、确定的，也是唯一真正能用的。
        val customPath = runCatching { ThemePreferences(context).customBackdrop() }.getOrNull()
            ?: return Result(null, null, diag = "未选择背景图")

        val f = java.io.File(customPath)
        if (!f.exists()) return Result(null, null, diag = "背景图文件已丢失，请重新选择")

        val stamp = f.lastModified() xor f.length()
        val hit = cached
        if (hit != null && cachedId == stamp.toInt()) return hit

        val fresh = runCatching { fromImageFile(f) }.getOrElse {
            Result(null, null, diag = "背景图读取失败：${it.javaClass.simpleName}")
        }
        cachedId = stamp.toInt()
        cached = fresh
        return fresh
    }

    /**
     * 把相册选中的图降采样后存进 App 私有目录并记下路径。
     *
     * 复制而不是记 URI：Photo Picker 给的 URI 权限是临时的，
     * 重启后可能失效；私有目录里的文件永远读得到。
     *
     * 审查条目 19 两处修正：
     *  1. 不再原图全量拷贝——先解码校验格式，再降采样到最长边 1440 转 JPEG，
     *     一张几十 MB 的原图不会原样占私有目录，取色解码也更快；
     *  2. 先写临时文件、成功才替换正式文件，失败保留原背景图，
     *     并返回人话错误给界面提示（以前失败静默、还把旧图冲掉）。
     *
     * @return null 表示成功，否则是失败原因（给用户看的文案）
     */
    fun saveCustomBackdrop(context: Context, uri: android.net.Uri): String? {
        val dir = java.io.File(context.filesDir, "backdrop").apply { mkdirs() }
        val out = java.io.File(dir, "custom.img")
        val tmp = java.io.File(dir, "custom.img.tmp")
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            context.contentResolver.openInputStream(uri)?.use { input ->
                android.graphics.BitmapFactory.decodeStream(input, null, bounds)
            } ?: return "读不到这张图片"
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return "图片格式不支持，换一张试试"
            }
            // 降采样到最长边约 1440：背景层本来就只取 48px 缩略图，
            // 存原图纯属占空间；1440 留足将来直接展示的余量。
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1440) {
                sample *= 2
            }
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
            }
            val bitmap = context.contentResolver.openInputStream(uri)?.use { input ->
                android.graphics.BitmapFactory.decodeStream(input, null, opts)
            } ?: return "图片解码失败，换一张试试"
            try {
                tmp.outputStream().use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                        return "图片保存失败"
                    }
                }
            } finally {
                bitmap.recycle()
            }
            if (!tmp.renameTo(out)) {
                // rename 跨文件系统等极端情况失败时退回拷贝
                tmp.inputStream().use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
                tmp.delete()
            }
            ThemePreferences(context).setCustomBackdrop(out.absolutePath)
            cachedId = Int.MIN_VALUE   // 让下次 get() 重算
            cached = null
            null
        } catch (e: Exception) {
            tmp.delete()
            "保存失败（${e.javaClass.simpleName}）"
        }
    }

    fun clearCustomBackdrop(context: Context) {
        runCatching {
            ThemePreferences(context).customBackdrop()?.let { java.io.File(it).delete() }
        }
        ThemePreferences(context).setCustomBackdrop(null)
        cachedId = Int.MIN_VALUE
        cached = null
    }

    /** 从任意图片文件取色 + 缩略图。逻辑与壁纸路径一致，只是数据源不同。 */
    private fun fromImageFile(f: java.io.File): Result {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.absolutePath, bounds)
        val ow = bounds.outWidth
        val oh = bounds.outHeight
        if (ow <= 0 || oh <= 0) return Result(null, null, diag = "图片无法解码（格式不支持？）")

        // 先按 inSampleSize 粗降采样，避免一张 4000px 的照片直接解到内存
        var sample = 1
        while (ow / sample > SAMPLE * 4 && oh / sample > SAMPLE * 4) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val full = android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
            ?: return Result(null, null, diag = "图片解码失败")

        val scale = SAMPLE.toFloat() / max(full.width, full.height)
        val tw = (full.width * scale).toInt().coerceAtLeast(1)
        val th = (full.height * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(full, tw, th, true)
        if (small !== full) full.recycle()

        val accent = constrainAccent(small)
        val hex = accent?.let { c ->
            String.format("#%02X%02X%02X",
                (c.red * 255).toInt(), (c.green * 255).toInt(), (c.blue * 255).toInt())
        }
        return Result(
            accent = accent,
            backdrop = small.asImageBitmap(),
            diag = "自定义背景 ${ow}×${oh} → 强调色 ${hex ?: "未提取到主色"}",
        )
    }

    /**
     * 从缩略图取主色相，压回橙色家族。
     *
     * 取样策略：忽略过暗与过亮的像素（天空、纯黑边），只看中间调，
     * 用饱和度加权平均 —— 一张照片的主体色通常在中间调里。
     */
    private fun constrainAccent(bmp: Bitmap): Color? {
        var hueX = 0.0
        var hueY = 0.0
        var totalWeight = 0.0

        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)

        for (p in px) {
            val r = (p shr 16 and 0xFF) / 255f
            val g = (p shr 8 and 0xFF) / 255f
            val b = (p and 0xFF) / 255f

            val maxC = max(r, max(g, b))
            val minC = minOf(r, g, b)
            val light = (maxC + minC) / 2f
            val delta = maxC - minC

            // 过暗、过亮、接近灰的像素不参与色相统计
            if (light < 0.15f || light > 0.85f || delta < 0.04f) continue

            val sat = if (light > 0.5f) delta / (2f - maxC - minC) else delta / (maxC + minC)
            if (sat < 0.15f) continue

            val hue = when (maxC) {
                r -> 60f * (((g - b) / delta) % 6f)
                g -> 60f * (((b - r) / delta) + 2f)
                else -> 60f * (((r - g) / delta) + 4f)
            }.let { if (it < 0) it + 360f else it }

            // 用饱和度当权重：颜色越浓，越能代表这张壁纸的倾向
            val weight = sat.toDouble()
            val rad = Math.toRadians(hue.toDouble())
            hueX += kotlin.math.cos(rad) * weight
            hueY += kotlin.math.sin(rad) * weight
            totalWeight += weight
        }

        if (totalWeight < 1.0) return null   // 壁纸几乎无彩色（纯黑白），没有可提取的倾向

        val avgHue = ((Math.toDegrees(kotlin.math.atan2(hueY, hueX)) + 360) % 360).toFloat()

        // 把壁纸色相朝基准橙靠拢，最多偏 MAX_SHIFT
        var shift = avgHue - BASE_HUE
        if (shift > 180f) shift -= 360f
        if (shift < -180f) shift += 360f
        shift = shift.coerceIn(-MAX_SHIFT, MAX_SHIFT)

        val finalHue = (BASE_HUE + shift + 360f) % 360f

        // 明度/饱和度锁定，只让色相变化
        return hslToColor(finalHue, LOCKED_SAT, LOCKED_LIGHT)
    }

    private fun hslToColor(h: Float, s: Float, l: Float): Color {
        val c = (1f - abs(2f * l - 1f)) * s
        val x = c * (1f - abs((h / 60f) % 2f - 1f))
        val m = l - c / 2f
        val (r, g, b) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return Color(
            red = (r + m).coerceIn(0f, 1f),
            green = (g + m).coerceIn(0f, 1f),
            blue = (b + m).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }
}
