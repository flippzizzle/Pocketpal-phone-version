package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        MemoryEntry::class,
        ConversationEntity::class,
        ChatMessageEntity::class,
        LessonEntity::class,
        QuizAttemptEntity::class,
        CodingProjectEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class PocketPalDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao
    abstract fun chatDao(): ChatDao
    abstract fun trainingDao(): TrainingDao
    abstract fun projectDao(): ProjectDao

    companion object {
        const val DATABASE_NAME = "pocketpal_permanent.db"

        @Volatile
        private var INSTANCE: PocketPalDatabase? = null

        fun getInstance(context: Context): PocketPalDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    PocketPalDatabase::class.java,
                    DATABASE_NAME
                )
                    .fallbackToDestructiveMigration(dropAllTables = false)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
