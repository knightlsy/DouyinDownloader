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

    @Query("DELETE FROM pending_tasks")
    fun deleteAll()
}
