package com.example.vanish

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * VANISH PROJECT: PERSISTENCE LAYER
 * Encrypted Room database backed by SQLCipher 4.6.1 (16 KB page aligned).
 */
@Database(entities = [Message::class, OutboxEntry::class], version = 4, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao

    companion object {
        private const val TAG = "AppDatabase"
        private const val DB_NAME = "v_sys_cache.db"

        /** Adds the outbox. Existing messages are left as they are. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `outbox` (`messageId` TEXT NOT NULL, `friendId` TEXT NOT NULL, " +
                        "`wireJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`messageId`))"
                )
            }
        }

        /** Adds delivery and read times. Older received messages count as already reported. */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `deliveredAt` INTEGER")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `readAt` INTEGER")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `receiptState` INTEGER NOT NULL DEFAULT 2")
            }
        }

        /** Remembers for each message how it is covered. Older ones never recorded it and get the blur. */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `coverStyle` INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        suspend fun getDatabase(context: Context): AppDatabase {
            INSTANCE?.let { return it }
            return withContext(Dispatchers.IO) {
                synchronized(this@Companion) {
                    INSTANCE ?: buildDatabase(context.applicationContext).also { INSTANCE = it }
                }
            }
        }

        private fun buildDatabase(appContext: Context): AppDatabase {
            System.loadLibrary("sqlcipher")

            val crypto = CryptoManager.getInstance()
            val passphrase = crypto.getDatabasePassphrase()

            val hook = object : SQLiteDatabaseHook {
                override fun preKey(connection: SQLiteConnection) {
                    connection.executeRaw("PRAGMA cipher_compatibility = 4;", null, null)
                    connection.executeRaw("PRAGMA page_size = 16384;", null, null)
                    connection.executeRaw("PRAGMA mmap_size = 0;", null, null)
                }

                override fun postKey(connection: SQLiteConnection) {
                    // Disable memory security if mlock() is problematic
                    connection.executeRaw("PRAGMA cipher_memory_security = OFF;", null, null)
                    connection.executeRaw("PRAGMA secure_delete = ON;", null, null)
                    connection.executeRaw("PRAGMA auto_vacuum = FULL;", null, null)
                }
            }

            return try {
                // Do not manually zero `passphrase` right after constructing the factory:
                // Room opens the database lazily, so SQLCipher still needs the bytes on first open.
                // Setting clearPassphrase = true lets SQLCipher zero the array safely after keying;
                // closeInstance() clears INSTANCE so reopening always builds a fresh factory.
                val factory = SupportOpenHelperFactory(passphrase, hook, true)

                Room.databaseBuilder(
                    appContext,
                    AppDatabase::class.java,
                    DB_NAME
                )
                    .openHelperFactory(factory)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                    .build()
            } catch (t: Throwable) {
                passphrase.fill(0)
                Log.e(TAG, "Failed to initialize encrypted database", t)
                throw t
            }
        }

        fun closeInstance() {
            synchronized(this) {
                try {
                    INSTANCE?.let {
                        if (it.isOpen) {
                            it.close()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing encrypted database", e)
                } finally {
                    INSTANCE = null
                }
            }
        }
    }
}
