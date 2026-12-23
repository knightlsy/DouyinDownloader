package com.knightlsy.douyin.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface PendingTaskDao {
    @Query("SELECT * FROM pending_tasks")
    fun getAll(): List<PendingTaskEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(task: PendingTaskEntity)

    @Query("DELETE FROM pending_tasks WHERE id = :id")
    fun deleteById(id: String)

    /**
     * 按轮次删除（审查 13）：statusName 里编码了本轮 run token
     * （形如 `PENDING:<token>`），旧轮 job 的收尾删除只删自己那轮的记录，
     * 不会把重试新一轮刚落盘的 pending 误删掉。
     */
    @Query("DELETE FROM pending_tasks WHERE id = :id AND statusName = :statusName")
    fun deleteByIdAndStatus(id: String, statusName: String)

    @Query("DELETE FROM pending_tasks")
    fun deleteAll()
}
