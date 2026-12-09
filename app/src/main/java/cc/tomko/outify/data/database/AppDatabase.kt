package cc.tomko.outify.data.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import cc.tomko.outify.data.dao.AlbumArtistDao
import cc.tomko.outify.data.dao.AlbumDao
import cc.tomko.outify.data.dao.AlbumTrackDao
import cc.tomko.outify.data.dao.ArtistDao
import cc.tomko.outify.data.dao.EpisodeDao
import cc.tomko.outify.data.dao.LikedDao
import cc.tomko.outify.data.dao.LikedItemsDao
import cc.tomko.outify.data.dao.PlaylistDao
import cc.tomko.outify.data.dao.ShowDao
import cc.tomko.outify.data.dao.ShowEpisodeDao
import cc.tomko.outify.data.dao.TrackArtistDao
import cc.tomko.outify.data.dao.TrackDao
import cc.tomko.outify.data.dao.TrackFileDao
import cc.tomko.outify.data.database.album.AlbumArtistEntity
import cc.tomko.outify.data.database.album.AlbumTrackCrossRef
import cc.tomko.outify.data.database.playlist.PlaylistDiffEntity
import cc.tomko.outify.data.database.playlist.PlaylistItemEntity
import cc.tomko.outify.data.database.show.ShowEpisodeCrossRef
import cc.tomko.outify.data.database.track.CollectionOwnerEntity
import cc.tomko.outify.data.database.track.LikedEpisodeEntity
import cc.tomko.outify.data.database.track.LikedShowEntity
import cc.tomko.outify.data.database.track.LikedTrackEntity
import cc.tomko.outify.data.database.track.PlaylistTrackEntity

@Database(
    entities = [
        TrackEntity::class,
        TrackFileEntity::class,
        ArtistEntity::class,
        TrackArtistEntity::class,
        AlbumEntity::class,
        AlbumTrackCrossRef::class,
        AlbumArtistEntity::class,
        PlaylistEntity::class,
        PlaylistItemEntity::class,
        PlaylistDiffEntity::class,
        PlaylistTrackEntity::class,
        LikedTrackEntity::class,
        CollectionOwnerEntity::class,
        LikedEpisodeEntity::class,
        LikedShowEntity::class,
        LikedItemsEntity::class,
        ShowEntity::class,
        EpisodeEntity::class,
        ShowEpisodeCrossRef::class,
    ],
    version = 27,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun trackDao(): TrackDao
    abstract fun trackFileDao(): TrackFileDao
    abstract fun artistDao(): ArtistDao
    abstract fun trackArtistDao(): TrackArtistDao
    abstract fun albumDao(): AlbumDao
    abstract fun albumArtistDao(): AlbumArtistDao
    abstract fun albumTrackDao(): AlbumTrackDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun likedDao(): LikedDao
    abstract fun likedItemsDao(): LikedItemsDao
    abstract fun showDao(): ShowDao
    abstract fun episodeDao(): EpisodeDao
    abstract fun showEpisodeDao(): ShowEpisodeDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS liked_items (
                        uri TEXT NOT NULL PRIMARY KEY,
                        type TEXT NOT NULL,
                        addedAt INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent()
                )
            }
        }

        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS shows (
                        showId TEXT NOT NULL PRIMARY KEY,
                        uri TEXT NOT NULL,
                        name TEXT NOT NULL,
                        description TEXT NOT NULL,
                        publisher TEXT NOT NULL,
                        language TEXT NOT NULL,
                        isExplicit INTEGER NOT NULL,
                        mediaType TEXT NOT NULL,
                        consumptionOrder TEXT NOT NULL,
                        trailerUri TEXT NULL,
                        hasMusicAndTalk INTEGER NOT NULL,
                        isAudiobook INTEGER NOT NULL,
                        keywordsJson TEXT NOT NULL,
                        smallCoverUri TEXT,
                        mediumCoverUri TEXT,
                        largeCoverUri TEXT,
                        lastUpdated INTEGER NOT NULL
                    )
                """.trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_shows_showId ON shows (showId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_shows_lastUpdated ON shows (lastUpdated)")

                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episodes (
                        episodeId TEXT NOT NULL PRIMARY KEY,
                        uri TEXT NOT NULL,
                        name TEXT NOT NULL,
                        duration INTEGER NOT NULL,
                        description TEXT NOT NULL,
                        number INTEGER NOT NULL,
                        publishTime INTEGER NOT NULL,
                        language TEXT NOT NULL,
                        isExplicit INTEGER NOT NULL,
                        showName TEXT NOT NULL,
                        allowBackgroundPlayback INTEGER NOT NULL,
                        externalUrl TEXT NOT NULL,
                        episodeType TEXT NOT NULL,
                        hasMusicAndTalk INTEGER NOT NULL,
                        isAudiobookChapter INTEGER NOT NULL,
                        keywordsJson TEXT NOT NULL,
                        smallCoverUri TEXT,
                        mediumCoverUri TEXT,
                        largeCoverUri TEXT,
                        isLibraryItem INTEGER NOT NULL,
                        lastAccessed INTEGER NOT NULL,
                        lastUpdated INTEGER NOT NULL
                    )
                """.trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_episodes_episodeId ON episodes (episodeId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_episodes_lastAccessed ON episodes (lastAccessed)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_episodes_lastUpdated ON episodes (lastUpdated)")

                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS show_episodes (
                        showId TEXT NOT NULL,
                        episodeId TEXT NOT NULL,
                        position INTEGER NOT NULL,
                        PRIMARY KEY(showId, episodeId)
                    )
                """.trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_show_episodes_showId ON show_episodes (showId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_show_episodes_episodeId ON show_episodes (episodeId)")
            }
        }

        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS liked_episodes (
                        episodeId TEXT NOT NULL PRIMARY KEY,
                        position REAL NOT NULL,
                        addedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE liked_episodes ADD COLUMN showUri TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        private val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE episodes ADD COLUMN showUri TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        private val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE episodes ADD COLUMN fullyPlayed INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE episodes ADD COLUMN resumePositionMs INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        private val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS liked_shows (
                        showId TEXT NOT NULL PRIMARY KEY,
                        position REAL NOT NULL,
                        addedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE albums ADD COLUMN releaseYear INTEGER"
                )
                database.execSQL(
                    "ALTER TABLE albums ADD COLUMN releaseMonth INTEGER"
                )
                database.execSQL(
                    "ALTER TABLE albums ADD COLUMN releaseDay INTEGER"
                )

                database.execSQL("DELETE FROM album_artists")
                database.execSQL("DELETE FROM album_tracks")
                database.execSQL("DELETE FROM albums")
            }
        }

        internal val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS collection_owner (
                        slot INTEGER NOT NULL PRIMARY KEY,
                        accountId TEXT NOT NULL,
                        sessionId TEXT NOT NULL,
                        generation INTEGER NOT NULL,
                        active INTEGER NOT NULL
                    )
                """.trimIndent()
                )
            }
        }

        private val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE playlists ADD COLUMN capabilitiesJson TEXT")
            }
        }

        private val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE tracks ADD COLUMN isrc TEXT")

                // Removing cached tracks, so we can fill in isrc
                database.execSQL("DELETE FROM track_files")
                database.execSQL("DELETE FROM tracks")
            }
        }

        internal val COLLECTION_SESSION_CALLBACK = object : Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                // Process-local leases never survive a process restart.
                db.execSQL("UPDATE collection_owner SET active = 0")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "outify_database"
                )
                    .addMigrations(
                        MIGRATION_15_16,
                        MIGRATION_16_17,
                        MIGRATION_18_19,
                        MIGRATION_19_20,
                        MIGRATION_20_21,
                        MIGRATION_21_22,
                        MIGRATION_22_23,
                        MIGRATION_23_24,
                        MIGRATION_24_25,
                        MIGRATION_25_26,
                        MIGRATION_26_27,
                    )
                    .addCallback(COLLECTION_SESSION_CALLBACK)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
