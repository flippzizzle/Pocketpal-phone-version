package com.example.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class MemoryCategory(val label: String) {
    PERSONAL_PREFERENCE("Personal Preference"),
    TAUGHT_FACT("Taught Fact"),
    GENERAL_KNOWLEDGE("General Knowledge"),
    CORRECTION("Correction"),
    BEHAVIORAL_PREFERENCE("Behavioral Preference"),
    INSTRUCTION("Instruction"),
    LESSON("Lesson"),
    EXAMPLE("Example"),
    CONVERSATION_SUMMARY("Conversation Summary"),
    RESEARCH_FINDING("Research Finding"),
    CODING_PATTERN("Coding Pattern"),
    CUSTOM("Custom")
}

enum class MemorySourceType(val label: String) {
    USER_SUPPLIED("User-supplied"),
    FICTIONAL("Fictional world"),
    VERIFIED_EXTERNAL("Verified external"),
    UNVERIFIED_AI("Unverified AI note")
}

enum class VerificationStatus(val label: String) {
    VERIFIED("Verified"),
    USER_CONFIRMED("User-confirmed"),
    EXTERNAL_CITED("Cited source"),
    UNVERIFIED("Unverified"),
    SUPERSEDED("Superseded")
}

@Entity(
    tableName = "memories",
    indices = [
        Index(value = ["category"]),
        Index(value = ["isPinned"]),
        Index(value = ["supersededById"]),
        Index(value = ["updatedAt"])
    ]
)
data class MemoryEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val content: String,
    val category: String = MemoryCategory.TAUGHT_FACT.name,
    val tags: String = "", // comma-separated tags
    val sourceType: String = MemorySourceType.USER_SUPPLIED.name,
    val verificationStatus: String = VerificationStatus.USER_CONFIRMED.name,
    val citationUrl: String = "",
    val importance: Int = 3, // 1..5
    val retrievalCount: Int = 0,
    val lastAccessedAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val supersededById: Long? = null,
    val revisionHistoryJson: String = "[]",
    val isPinned: Boolean = false
)

@Entity(
    tableName = "conversations",
    indices = [Index(value = ["updatedAt"])]
)
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val summary: String = "",
    val modelId: String = "",
    val isPinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "chat_messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["conversationId"]), Index(value = ["timestamp"])]
)
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: Long,
    val role: String, // "user", "assistant", "system"
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val usedMemoryIdsJson: String = "[]",
    val citationsJson: String = "[]",
    val inferenceMode: String = "LOCAL_ONLY", // LOCAL_ONLY, LOCAL_PLUS_MEMORY, LOCAL_PLUS_WEB
    val ttftMs: Long = 0L,
    val tokensPerSec: Float = 0f,
    val errorMessage: String? = null
)

@Entity(
    tableName = "lessons",
    indices = [Index(value = ["subject"]), Index(value = ["createdAt"])]
)
data class LessonEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val subject: String,
    val information: String,
    val examples: String = "",
    val relatedConcepts: String = "",
    val question: String = "",
    val expectedAnswer: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "quiz_attempts",
    indices = [Index(value = ["lessonId"]), Index(value = ["timestamp"])]
)
data class QuizAttemptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val lessonId: Long?,
    val question: String,
    val expectedAnswer: String,
    val modelAnswer: String,
    val passedObjective: Boolean,
    val evaluationNotes: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "coding_projects",
    indices = [Index(value = ["updatedAt"])]
)
data class CodingProjectEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val description: String,
    val templateType: String, // "ARCADE", "PLATFORMER", "PUZZLE", "BLANK"
    val rootDirName: String,
    val entryFile: String = "index.html",
    val repairTaskStateJson: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
