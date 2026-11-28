package com.mvrk.vrka.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        JobEntity::class,
        AttemptEntity::class,
        PublicationBatchEntity::class,
        PublicationOutputEntity::class,
        CleanupTaskEntity::class,
        MigrationLedgerEntity::class,
        MigrationRecordEntity::class,
        DownloadSegmentEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class VrkaDatabase : RoomDatabase() {
    abstract fun jobDao(): JobDao
    abstract fun attemptDao(): AttemptDao
    abstract fun publicationBatchDao(): PublicationBatchDao
    abstract fun publicationOutputDao(): PublicationOutputDao
    abstract fun cleanupTaskDao(): CleanupTaskDao
    abstract fun migrationDao(): MigrationDao
    abstract fun downloadSegmentDao(): DownloadSegmentDao

    companion object {
        const val NAME = "vrka-storage.db"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE jobs ADD COLUMN playlist_group_id TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_jobs_playlist_group_id ON jobs(playlist_group_id)")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `download_segments` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`job_id` TEXT NOT NULL, " +
                        "`segment_index` INTEGER NOT NULL, " +
                        "`url` TEXT NOT NULL, " +
                        "`start_byte` INTEGER NOT NULL, " +
                        "`end_byte` INTEGER NOT NULL, " +
                        "`downloaded_bytes` INTEGER NOT NULL, " +
                        "`total_bytes` INTEGER NOT NULL, " +
                        "`etag` TEXT, " +
                        "`last_modified` TEXT, " +
                        "`part_filename` TEXT NOT NULL, " +
                        "`completed` INTEGER NOT NULL, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`job_id`) REFERENCES `jobs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE " +
                        ")",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_segments_job_id` ON `download_segments` (`job_id`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_download_segments_job_id_segment_index` ON `download_segments` (`job_id`, `segment_index`)")
            }
        }

        fun build(context: Context): VrkaDatabase =
            Room.databaseBuilder(context, VrkaDatabase::class.java, NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        db.execSQL("PRAGMA foreign_keys = ON")
                        db.query("PRAGMA busy_timeout = 5000").use { }
                        db.execSQL("PRAGMA synchronous = FULL")
                    }
                })
                .build()
    }
}
