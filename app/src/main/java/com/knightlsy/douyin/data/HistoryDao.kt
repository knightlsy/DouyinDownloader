package com.knightlsy.douyin.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface HistoryDao {
    @Query("SELECT * FROM download_history ORDER BY downloadTime DESC")
    fun getAll(): List<HistoryEntity>

    /**
     * 分页 + 搜索/类型过滤下推到 SQL。
     *
     * 历史页原来每次进页面全表读三遍（热读 + loadHistory 两次），
     * 历史几千条时明显卡顿。现在页面只按页取，搜索词和类型过滤
     * 在这里完成，不再依赖把全量数据拉到 UI 层过滤。
     *
     * @param query 已转义 LIKE 通配符的搜索词，空串 = 不过滤标题/作者
     * @param type ContentType 的 name，null = 全部类型
     */
    @Query(
        "SELECT * FROM download_history " +
            "WHERE (:type IS NULL OR contentType = :type) " +
            "AND (:query = '' OR title LIKE '%' || :query || '%' ESCAPE '\\' " +
            "OR author LIKE '%' || :query || '%' ESCAPE '\\' " +
            "OR originalUrl LIKE '%' || :query || '%' ESCAPE '\\' " +
            "OR contentId LIKE '%' || :query || '%' ESCAPE '\\') " +
            "ORDER BY downloadTime DESC LIMIT :limit OFFSET :offset"
    )
    fun getPage(query: String, type: String?, limit: Int, offset: Int): List<HistoryEntity>

    @Query("SELECT * FROM download_history WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<HistoryEntity>

    @Query("SELECT COUNT(*) FROM download_history")
    fun count(): Int

    @Query("SELECT * FROM download_history WHERE id = :id LIMIT 1")
    fun getById(id: String): HistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(item: HistoryEntity)

    @Query("DELETE FROM download_history WHERE id IN (:ids)")
    fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM download_history")
    fun deleteAll()
}
