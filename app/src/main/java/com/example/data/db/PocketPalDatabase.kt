package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MemoryEntry::class,
        ConversationEntity::class,
        ChatMessageEntity::class,
        LessonEntity::class,
        QuizAttemptEntity::class,
        CodingProjectEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class PocketPalDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao
    abstract fun chatDao(): ChatDao
    abstract fun trainingDao(): TrainingDao
    abstract fun projectDao(): ProjectDao

    companion object {
        const val DATABASE_NAME = "pocketpal_permanent.db"

        /**
         * Explicit nondestructive migration from schema v1 -> v2.
         * Adds persistent `repairTaskStateJson` to `coding_projects` while preserving
         * all existing memories, conversations, chat messages, lessons, quiz attempts, and projects.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                var hasColumn = false
                db.query("PRAGMA table_info(coding_projects)").use { cursor ->
                    val nameIdx = cursor.getColumnIndex("name")
                    while (cursor.moveToNext()) {
                        if (nameIdx >= 0 && cursor.getString(nameIdx) == "repairTaskStateJson") {
                            hasColumn = true
                            break
                        }
                    }
                }
                if (!hasColumn) {
                    db.execSQL("ALTER TABLE coding_projects ADD COLUMN repairTaskStateJson TEXT NOT NULL DEFAULT ''")
                }
            }
        }

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

        @Volatile
        private var INSTANCE: PocketPalDatabase? = null

        fun getInstance(context: Context): PocketPalDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    PocketPalDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
