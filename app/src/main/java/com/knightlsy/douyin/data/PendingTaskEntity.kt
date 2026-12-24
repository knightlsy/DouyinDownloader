package com.knightlsy.douyin.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 进行中的下载任务的持久化记录。
 *
 * 作用只有一个：进程被杀后重启，能从这张表里看出「上次有几个下载没跑完」。
 * 任务开始时插入，正常收尾（完成/失败/取消）时删除 —— 表里剩下的就是
 * 进程死亡时来不及删的残留，也就是被中断的任务。
 */
@Entity(tableName = "pending_tasks")
data class PendingTaskEntity(
    /** 与 DownloadTask.id 同值，任务生命周期内不变（重试会 REPLACE 覆盖）。 */
    @PrimaryKey val id: String,
    val title: String,
    val contentId: String,
    /** ContentType.name（VIDEO / IMAGE_COLLECTION）。 */
    val contentType: String,
    val originalUrl: String,
    /**
     * `PENDING:<runToken>`：建任务即落盘（排队中被杀也能恢复提示），
     * token 区分重试轮次。暂停时改写为 `PAUSED:<runToken>` 并保留，
     * 进程被杀后重启按已暂停提示恢复；继续/取消/删除时清除。
     */
    val statusName: String,
    val createdAt: Long,
)
