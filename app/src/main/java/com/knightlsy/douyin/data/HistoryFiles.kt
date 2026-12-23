package com.knightlsy.douyin.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File

/**
 * 历史记录里 downloadedFiles 条目的统一解析（审查条目 7 / 8 / 29）。
 *
 * 条目有三种形态：
 *  1. `content://...` —— MediaStore Uri（App 内下载、模块新记录）；
 *  2. `/storage/...` —— 旧式绝对路径（API 28- 落盘）；
 *  3. 裸文件名 `douyin_xxx.mp4` —— 模块旧记录只存了文件名，
 *     靠 MediaStore 按 DISPLAY_NAME 在各集合里兼容查找。
 *
 * 存在性必须真查：content Uri 以前一律放行，用户在相册删了文件后
 * 点历史记录进播放器黑屏/报错，而不是「文件已不存在」提示。
 */
object HistoryFiles {

    /** 按名兼容查找要扫的集合：新记录分类型落 Movies/Pictures/Music，旧记录在 Download。 */
    private fun collections(): List<Uri> {
        val list = mutableListOf<Uri>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            list += MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        list += MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        list += MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        list += MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        return list
    }

    /**
     * 把条目解析成可打开的地址（content Uri 字符串或绝对路径），
     * 文件不存在/查不到返回 null（界面据此标「仅记录」或给不存在提示）。
     */
    fun resolve(context: Context, entry: String): String? {
        val trimmed = entry.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("content://") ->
                if (contentExists(context, Uri.parse(trimmed))) trimmed else null
            trimmed.startsWith("/") ->
                if (File(trimmed).isFile) trimmed else null
            else -> findByDisplayName(context, trimmed)?.toString()
        }
    }

    fun exists(context: Context, entry: String): Boolean = resolve(context, entry) != null

    /** content Uri 是否还指向一个存在的 MediaStore 条目。 */
    fun contentExists(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns._ID),
            null,
            null,
            null,
        )?.use { it.moveToFirst() } ?: false
    } catch (_: Exception) {
        // SecurityException（别的 App 创建的条目无权读）/ IllegalArgumentException
        // 都按「打不开」处理，界面走不存在提示而不是黑屏。
        false
    }

    /** 裸文件名 → MediaStore Uri（旧模块记录兼容）。查不到返回 null。 */
    fun findByDisplayName(context: Context, displayName: String): Uri? {
        for (collection in collections()) {
            try {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    arrayOf(displayName),
                    MediaStore.MediaColumns.DATE_ADDED + " DESC",
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        return Uri.withAppendedPath(
                            collection,
                            cursor.getLong(0).toString(),
                        )
                    }
                }
            } catch (_: Exception) {
                // 某个集合查不了（权限/ROM 差异）不影响其余集合
            }
        }
        return null
    }

    /**
     * 给人看的保存位置，如「相册 · Movies/Douyin」。
     * 以前完成卡直接把 content:// Uri 切一段显示，用户根本不知道文件在哪。
     */
    fun displayLocation(context: Context, entry: String, type: ContentType): String {
        val trimmed = entry.trim()
        if (trimmed.startsWith("content://")) {
            relativePathOf(context, Uri.parse(trimmed))?.let { rel ->
                return "相册 · ${rel.trimEnd('/')}"
            }
            return when (type) {
                ContentType.VIDEO -> "相册 · Movies/${DownloadSettings.DEFAULT_ALBUM}"
                ContentType.IMAGE_COLLECTION, ContentType.LIVE ->
                    "相册 · Pictures/${DownloadSettings.DEFAULT_ALBUM}"
                ContentType.AUDIO -> "音乐 · Music/${DownloadSettings.DEFAULT_ALBUM}"
            }
        }
        if (trimmed.startsWith("/")) {
            val dir = trimmed
                .substringAfter("/storage/emulated/0/", trimmed)
                .substringBeforeLast("/", "")
            return if (dir.isBlank()) "本地存储" else dir
        }
        // 裸文件名（模块旧记录）：落点是 Download 目录
        return "Download"
    }

    private fun relativePathOf(context: Context, uri: Uri): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() }
                else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 删除条目指向的本地文件（条目 29：删除记录时可选同时删文件）。
     * 返回是否真的删掉了；查不到/无权删都返回 false，由调用方如实计数提示。
     */
    fun delete(context: Context, entry: String): Boolean {
        val resolved = resolve(context, entry) ?: return false
        return try {
            if (resolved.startsWith("content://")) {
                context.contentResolver.delete(Uri.parse(resolved), null, null) > 0
            } else {
                File(resolved).delete()
            }
        } catch (_: Exception) {
            false
        }
    }
}
