package com.example.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY isPinned DESC, updatedAt DESC")
    fun observeAllMemories(): Flow<List<MemoryEntry>>

    @Query("SELECT * FROM memories WHERE supersededById IS NULL ORDER BY isPinned DESC, updatedAt DESC")
    suspend fun getActiveMemories(): List<MemoryEntry>

    @Query("SELECT * FROM memories ORDER BY updatedAt DESC")
    suspend fun getAllMemoriesOnce(): List<MemoryEntry>

    @Query("SELECT * FROM memories WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): MemoryEntry?

    @Query("SELECT * FROM memories WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<MemoryEntry>

    @Query("SELECT COUNT(*) FROM memories WHERE supersededById IS NULL")
    fun observeActiveCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM memories WHERE category = 'CORRECTION' AND supersededById IS NULL")
    fun observeCorrectionCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: MemoryEntry): Long

    @Update
    suspend fun update(entry: MemoryEntry)

    @Delete
    suspend fun delete(entry: MemoryEntry)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("UPDATE memories SET retrievalCount = retrievalCount + 1, lastAccessedAt = :now WHERE id IN (:ids)")
    suspend fun recordAccess(ids: List<Long>, now: Long = System.currentTimeMillis())

    @Transaction
    suspend fun supersedeMemory(oldId: Long, newEntry: MemoryEntry): Long {
        val newId = insert(newEntry)
        val old = getById(oldId)
        if (old != null) {
            update(
                old.copy(
                    supersededById = newId,
                    verificationStatus = VerificationStatus.SUPERSEDED.name,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        return newId
    }
}

@Dao
interface ChatDao {
    @Query("SELECT * FROM conversations ORDER BY isPinned DESC, updatedAt DESC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations ORDER BY id ASC")
    suspend fun getAllConversationsOnce(): List<ConversationEntity>

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatestConversation(): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun getConversationById(id: Long): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConversation(conversation: ConversationEntity): Long

    @Update
    suspend fun updateConversation(conversation: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteConversation(id: Long)

    @Query("SELECT * FROM chat_messages WHERE conversationId = :conversationId ORDER BY timestamp ASC, id ASC")
    fun observeMessages(conversationId: Long): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE conversationId = :conversationId ORDER BY timestamp ASC, id ASC")
    suspend fun getMessagesOnce(conversationId: Long): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages ORDER BY conversationId ASC, timestamp ASC, id ASC")
    suspend fun getAllMessagesOnce(): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages WHERE content LIKE '%' || :query || '%' ORDER BY timestamp DESC LIMIT 50")
    suspend fun searchMessages(query: String): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity): Long

    @Update
    suspend fun updateMessage(message: ChatMessageEntity)

    @Query("DELETE FROM chat_messages WHERE id = :messageId")
    suspend fun deleteMessage(messageId: Long)

    @Query("DELETE FROM chat_messages WHERE conversationId = :conversationId AND id > :afterMessageId")
    suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long)
}

@Dao
interface TrainingDao {
    @Query("SELECT * FROM lessons ORDER BY createdAt DESC")
    fun observeLessons(): Flow<List<LessonEntity>>

    @Query("SELECT * FROM lessons ORDER BY createdAt DESC")
    suspend fun getLessonsOnce(): List<LessonEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLesson(lesson: LessonEntity): Long

    @Query("DELETE FROM lessons WHERE id = :id")
    suspend fun deleteLesson(id: Long)

    @Query("SELECT * FROM quiz_attempts ORDER BY timestamp DESC")
    fun observeQuizAttempts(): Flow<List<QuizAttemptEntity>>

    @Query("SELECT * FROM quiz_attempts ORDER BY timestamp ASC")
    suspend fun getAllQuizAttemptsOnce(): List<QuizAttemptEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertQuizAttempt(attempt: QuizAttemptEntity): Long
}

@Dao
interface ProjectDao {
    @Query("SELECT * FROM coding_projects ORDER BY updatedAt DESC")
    fun observeProjects(): Flow<List<CodingProjectEntity>>

    @Query("SELECT * FROM coding_projects ORDER BY updatedAt DESC")
    suspend fun getProjectsOnce(): List<CodingProjectEntity>

    @Query("SELECT * FROM coding_projects WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): CodingProjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(project: CodingProjectEntity): Long

    @Update
    suspend fun update(project: CodingProjectEntity)

    @Query("UPDATE coding_projects SET repairTaskStateJson = :stateJson, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateRepairTaskState(id: Long, stateJson: String, updatedAt: Long = System.currentTimeMillis())

    @Query("DELETE FROM coding_projects WHERE id = :id")
    suspend fun deleteById(id: Long)
}
