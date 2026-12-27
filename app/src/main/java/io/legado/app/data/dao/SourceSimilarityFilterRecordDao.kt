package io.legado.app.data.dao

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.legado.app.data.entities.SourceSimilarityFilterRecord

@Dao
interface SourceSimilarityFilterRecordDao {

    @Query("SELECT * FROM source_similarity_filter_records WHERE benchmarkHash = :benchmarkHash")
    fun getByBenchmarkHash(benchmarkHash: String): List<SourceSimilarityFilterRecord>

    @Query("SELECT EXISTS(SELECT 1 FROM book_sources WHERE bookSourceUrl = :url)")
    fun sourceExists(url: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(record: SourceSimilarityFilterRecord)

    @Transaction
    fun upsertIfSourceExists(record: SourceSimilarityFilterRecord): Boolean {
        if (!sourceExists(record.bookSourceUrl)) return false
        return try {
            insert(record)
            true
        } catch (_: SQLiteConstraintException) {
            false
        }
    }
}
