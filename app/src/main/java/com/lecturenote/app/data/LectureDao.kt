package com.lecturenote.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LectureDao {

    @Query("SELECT * FROM recordings ORDER BY createdAt DESC")
    fun observeRecordings(): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM recordings WHERE id = :id LIMIT 1")
    fun observeRecording(id: String): Flow<RecordingEntity?>

    @Query("SELECT * FROM recordings WHERE id = :id LIMIT 1")
    suspend fun getRecording(id: String): RecordingEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRecording(recording: RecordingEntity)

    @Query("UPDATE recordings SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: String, title: String)

    @Query("UPDATE recordings SET durationMs = :durationMs WHERE id = :id")
    suspend fun updateDuration(id: String, durationMs: Long)

    @Query("DELETE FROM recordings WHERE id = :id")
    suspend fun deleteRecording(id: String)

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY segmentIndex ASC")
    fun observeSegments(recordingId: String): Flow<List<SegmentEntity>>

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY segmentIndex ASC")
    suspend fun getSegments(recordingId: String): List<SegmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSegment(segment: SegmentEntity): Long

    @Query("UPDATE segments SET text = :text, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSegmentText(id: Long, text: String, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE segments SET text = :text, endMs = :endMs, translation = NULL, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSegmentMerged(id: Long, text: String, endMs: Long, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE segments SET translation = :translation, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSegmentTranslation(id: Long, translation: String, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE segments SET text = :text, translation = :translation, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSegmentBoth(id: Long, text: String, translation: String, updatedAt: Long = System.currentTimeMillis())

    @Query("DELETE FROM segments WHERE id IN (:ids)")
    suspend fun deleteSegmentsByIds(ids: List<Long>)

    @Query("SELECT * FROM segments WHERE id = :id LIMIT 1")
    suspend fun getSegmentById(id: Long): SegmentEntity?

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY segmentIndex DESC LIMIT :limit")
    suspend fun getRecentSegmentsDesc(recordingId: String, limit: Int): List<SegmentEntity>
}
