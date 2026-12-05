package cc.tomko.outify.data.repository

import android.util.Log
import androidx.room.withTransaction
import cc.tomko.outify.data.dao.AlbumDao
import cc.tomko.outify.data.dao.LikedDao
import cc.tomko.outify.data.database.AppDatabase
import cc.tomko.outify.data.database.EpisodeEntity
import cc.tomko.outify.data.database.ShowEntity
import cc.tomko.outify.data.database.TrackWithArtists
import cc.tomko.outify.data.database.album.AlbumWithArtists
import cc.tomko.outify.data.database.track.CollectionOwnerEntity
import cc.tomko.outify.data.database.track.LikedEpisodeEntity
import cc.tomko.outify.data.database.track.LikedShowEntity
import cc.tomko.outify.data.database.track.LikedTrackEntity
import cc.tomko.outify.data.metadata.EpisodeMetadataHelper
import cc.tomko.outify.data.metadata.Metadata
import cc.tomko.outify.data.metadata.ShowMetadataHelper
import cc.tomko.outify.data.metadata.TrackMetadataHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

@Singleton
class LikedRepository @Inject constructor(
    private val db: AppDatabase,
    private val likedDao: LikedDao,
    private val albumDao: AlbumDao,
    private val trackMetadataHelper: TrackMetadataHelper,
    private val episodeMetadataHelper: EpisodeMetadataHelper,
    private val showMetadataHelper: ShowMetadataHelper,
    private val metadata: Metadata,
    private val collectionSessions: CollectionSessionState,
) {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val trackSyncMutex = Mutex()

    companion object {
        private const val TAG = "LikedRepository"
        private const val SUBSTRING_OFFSET = "spotify:track:".length
        private const val EPISODE_SUBSTRING_OFFSET = "spotify:episode:".length
        private const val SHOW_SUBSTRING_OFFSET = "spotify:show:".length
    }

    @Suppress("UNUSED_PARAMETER") // forceSync retained for callers; only missing metadata needs fetching.
    suspend fun syncLikedTracks(
        forceSync: Boolean = false,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        val lease = collectionSessions.requireCurrent()
        try {
            val ids = reconcileLikedTrackUris(lease).second
            for ((index, batch) in ids.chunked(500).withIndex()) {
                collectionSessions.ensureCurrent(lease)
                trackMetadataHelper.cacheTracks(batch.map { "spotify:track:$it" })
                collectionSessions.ensureCurrent(lease)
                onProgress(min((index + 1) * 500, ids.size), ids.size)
                yield()
            }
            collectionSessions.ensureCurrent(lease)
            if (ids.isEmpty()) onProgress(0, 0)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            collectionSessions.ensureCurrent(lease)
            Log.e(TAG, "Could not sync liked tracks; keeping cached data", error)
            false
        }
    }

    /**
     * Reads collection-v2 pages and updates only changed membership rows.
     * Returns true if anything changed.
     */
    suspend fun syncLikedUris(): Boolean =
        reconcileLikedTrackUris(collectionSessions.requireCurrent()).first

    /** Activate only verified account membership. Legacy unowned rows cannot be attributed safely. */
    suspend fun activateCollectionSession(lease: CollectionLease) = trackSyncMutex.withLock {
        db.withTransaction {
            collectionSessions.ensureCurrent(lease)
            if (likedDao.getCollectionOwner()?.accountId != lease.session.accountId) {
                likedDao.clearAll()
                likedDao.clearAllEpisodes()
                likedDao.clearAllShows()
            }
            likedDao.setCollectionOwner(
                CollectionOwnerEntity(
                    accountId = lease.session.accountId,
                    sessionId = lease.session.sessionId,
                    generation = lease.generation,
                    active = true,
                )
            )
            collectionSessions.ensureCurrent(lease)
        }
    }

    suspend fun deactivateCollectionSession(lease: CollectionLease) {
        likedDao.deactivateCollection(lease.session.sessionId, lease.generation)
    }

    /** Recover missing metadata too, including batches interrupted on a previous run. */
    suspend fun syncLikedTracksFromCollection(lease: CollectionLease) =
        withContext(Dispatchers.IO) {
            val ids = reconcileLikedTrackUris(lease).second
            ids.chunked(500).forEach { batch ->
                collectionSessions.ensureCurrent(lease)
                trackMetadataHelper.cacheTracks(batch.map { "spotify:track:$it" })
                collectionSessions.ensureCurrent(lease)
            }
        }

    suspend fun applyCollectionChanges(
        lease: CollectionLease,
        changes: List<CollectionTrackChange>
    ) = withContext(Dispatchers.IO) {
        val added = trackSyncMutex.withLock {
            ensureOwner(lease)
            val change =
                applyTrackChanges(likedDao.getSnapshot(), changes, System.currentTimeMillis())
            persistMembership(change, lease)
            change.addedUris
        }
        added.chunked(500).forEach {
            collectionSessions.ensureCurrent(lease)
            trackMetadataHelper.cacheTracks(it)
            collectionSessions.ensureCurrent(lease)
        }
    }

    private suspend fun reconcileLikedTrackUris(lease: CollectionLease): Pair<Boolean, List<String>> {
        // Finish every remote page before opening the write transaction.
        collectionSessions.ensureCurrent(lease)
        val remote = metadata.getSavedTracks()
        collectionSessions.ensureSource(lease, remote.session)
        return trackSyncMutex.withLock {
            ensureOwner(lease)
            val change = reconcileSavedTracks(
                remote.tracks,
                likedDao.getSnapshot(),
                System.currentTimeMillis()
            )
            persistMembership(change, lease)
            change.changed to remote.tracks.map { it.uri.removePrefix("spotify:track:") }
        }
    }

    private suspend fun ensureOwner(lease: CollectionLease) {
        collectionSessions.ensureCurrent(lease)
        val owner = likedDao.getCollectionOwner()
        if (owner == null || !owner.active || owner.accountId != lease.session.accountId ||
            owner.sessionId != lease.session.sessionId || owner.generation != lease.generation
        ) throw StaleCollectionSessionException()
    }

    private suspend fun persistMembership(
        change: SavedTrackReconciliation,
        lease: CollectionLease
    ) {
        db.withTransaction {
            ensureOwner(lease)
            change.removedIds.chunked(500).forEach { likedDao.deleteAll(it) }
            change.upserts.chunked(500).forEach { likedDao.insertAll(it) }
            // Roll back if a reconnect/account switch happened while writes suspended.
            collectionSessions.ensureCurrent(lease)
        }
    }

    /**
     * Emits TrackWithArtists rows for every liked song that has metadata cached.
     */
    fun observeLikedTracksWithDetails(): Flow<List<TrackWithArtists>> =
        likedDao.observeLikedTracksWithDetails()

    fun observeSearchLikedTracks(query: String): Flow<List<TrackWithArtists>> =
        likedDao.observeSearchLikedTracks(query)

    fun observeCount(): Flow<Int> = likedDao.observeCount()

    val likedCountState = likedDao.observeCount()
        .stateIn(scope, SharingStarted.Eagerly, 0)

    suspend fun isLiked(trackId: String): Boolean = likedDao.containsTrack(trackId)

    /**
     * Adds a track to the liked list (optimistic UI update)
     * Appends to the end of the list
     */
    suspend fun addLiked(trackId: String) {
        val lease = collectionSessions.requireCurrent()
        trackSyncMutex.withLock {
            db.withTransaction {
                ensureOwner(lease)
                val currentCount = likedDao.getLikedIds().size
                likedDao.insert(
                    LikedTrackEntity(
                        trackId = trackId,
                        position = currentCount.toDouble(),
                        addedAt = System.currentTimeMillis()
                    )
                )
                collectionSessions.ensureCurrent(lease)
            }
        }
    }

    /**
     * Removes a track from the liked list (optimistic UI update)
     * @return whether a row was actually removed
     */
    suspend fun removeLiked(trackId: String): Boolean {
        val lease = collectionSessions.requireCurrent()
        return trackSyncMutex.withLock {
            db.withTransaction {
                ensureOwner(lease)
                val removed = likedDao.delete(trackId) > 0
                collectionSessions.ensureCurrent(lease)
                removed
            }
        }
    }

    /**
     * Fetches (or confirms cached) metadata for a window of liked tracks.
     */
    suspend fun ensureWindowLoaded(offset: Int, size: Int) {
        val ids = likedDao.getIdsWindow(limit = size, offset = offset)
        if (ids.isNotEmpty()) {
            trackMetadataHelper.getTrackMetadata(ids.map { "spotify:track:$it" })
        }
    }

    suspend fun getAlbumsForTracks(tracks: List<TrackWithArtists>): Map<String, AlbumWithArtists?> {
        val albumIds = tracks.mapNotNull { it.track.albumId }.distinct()
        if (albumIds.isEmpty()) return emptyMap()
        return albumIds.chunked(500).flatMap { albumDao.getAlbumsWithArtists(it) }
            .associateBy { it.album.albumId }
    }

    /**
     * Gets the index of a track by its URI in the liked tracks list.
     * Returns the 0-based index, or -1 if not found.
     */
    suspend fun getTrackIndex(trackUri: String): Int {
        val trackId = trackUri.substringAfterLast(":")
        val allIds = likedDao.getLikedIds()
        return allIds.indexOf(trackId)
    }

    // ── Episodes ──────────────────────────────────────────────────────────

    suspend fun syncLikedEpisodes(
        forceSync: Boolean = false,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        val pageSize = 20
        val perPageDelayMs = 100L
        val maxRetries = 3
        val initialBackoffMs = 500L

        try {
            if (!syncLikedEpisodeUris() && !forceSync) return@withContext false

            yield()
            var offset = 0
            var anyFetched = false
            val total = likedDao.getEpisodeCount()

            while (true) {
                val ids = likedDao.getEpisodeIdsWindow(limit = pageSize, offset = offset)
                if (ids.isEmpty()) break

                val uris = ids.map { "spotify:episode:$it" }

                var attempt = 0
                var succeeded = false
                var backoff = initialBackoffMs

                while (attempt < maxRetries && !succeeded) {
                    try {
                        val fetched = episodeMetadataHelper.getEpisodeMetadata(uris)

                        if (fetched.isNotEmpty()) {
                            anyFetched = true
                        }

                        succeeded = true
                    } catch (e: Exception) {
                        attempt++
                        if (attempt >= maxRetries) {
                            Log.e(
                                TAG,
                                "Failed fetching metadata for liked episodes (offset=$offset).",
                                e
                            )
                            return@withContext false
                        } else {
                            Log.w(
                                TAG,
                                "Transient failure fetching episode metadata (offset=$offset), retrying in $backoff ms (attempt=$attempt).",
                                e
                            )
                            delay(backoff)
                            backoff = min(backoff * 2, 10_000L)
                        }
                    }
                }

                val processed = min(offset + pageSize, total)
                onProgress(processed, total)

                yield()
                delay(perPageDelayMs)
                offset += pageSize
            }

            Log.d(TAG, "syncLikedEpisodes finished; anyFetched=$anyFetched")
            return@withContext true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.e(TAG, "syncLikedEpisodes failed unexpectedly", t)
            return@withContext false
        }
    }

    suspend fun syncLikedEpisodeUris(): Boolean {
        val lease = collectionSessions.requireCurrent()
        collectionSessions.ensureSource(lease, metadata.getCollectionSession())
        val remote = metadata.getSavedEpisodeInfo()
        collectionSessions.ensureSource(lease, metadata.getCollectionSession())
        val cached = likedDao.getLikedEpisodeIds()

        if (remote.size == cached.size) {
            var allMatch = true
            for ((i, pair) in remote.withIndex()) {
                if (pair.first.length <= EPISODE_SUBSTRING_OFFSET || pair.first.substring(
                        EPISODE_SUBSTRING_OFFSET
                    ) != cached[i]
                ) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) return false
        }

        Log.d(TAG, "Liked episodes changed (${cached.size} → ${remote.size}), resyncing")
        trackSyncMutex.withLock {
            db.withTransaction {
                ensureOwner(lease)
                likedDao.clearAllEpisodes()
                val now = System.currentTimeMillis()
                remote.forEachIndexed { i, (episodeUri, showUri) ->
                    likedDao.insertEpisode(
                        LikedEpisodeEntity(
                            episodeId = episodeUri.substring(EPISODE_SUBSTRING_OFFSET),
                            position = i.toDouble(),
                            addedAt = now,
                            showUri = showUri,
                        )
                    )
                }
                collectionSessions.ensureCurrent(lease)
            }
        }
        return true
    }

    fun observeLikedEpisodesWithDetails(): Flow<List<EpisodeEntity>> =
        likedDao.observeLikedEpisodesWithDetails()

    fun observeSearchLikedEpisodes(query: String): Flow<List<EpisodeEntity>> =
        likedDao.observeSearchLikedEpisodes(query)

    fun observeEpisodeCount(): Flow<Int> = likedDao.observeEpisodeCount()

    val likedEpisodeCountState = likedDao.observeEpisodeCount()
        .stateIn(scope, SharingStarted.Eagerly, 0)

    suspend fun isLikedEpisode(episodeId: String): Boolean = likedDao.containsEpisode(episodeId)

    suspend fun addLikedEpisode(episodeId: String) {
        val currentCount = likedDao.getLikedEpisodeIds().size
        likedDao.insertEpisode(
            LikedEpisodeEntity(
                episodeId = episodeId,
                position = currentCount.toDouble(),
                addedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun removeLikedEpisode(episodeId: String) {
        likedDao.deleteEpisode(episodeId)
    }

    suspend fun ensureEpisodeWindowLoaded(offset: Int, size: Int) {
        val ids = likedDao.getEpisodeIdsWindow(limit = size, offset = offset)
        if (ids.isNotEmpty()) {
            episodeMetadataHelper.getEpisodeMetadata(ids.map { "spotify:episode:$it" })
        }
    }

    suspend fun getEpisodeIndex(episodeUri: String): Int {
        val episodeId = episodeUri.substringAfterLast(":")
        val allIds = likedDao.getLikedEpisodeIds()
        return allIds.indexOf(episodeId)
    }

    // ── Shows ──────────────────────────────────────────────────────────

    suspend fun syncLikedShows(
        forceSync: Boolean = false,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        val pageSize = 20
        val perPageDelayMs = 100L
        val maxRetries = 3
        val initialBackoffMs = 500L

        try {
            if (!syncLikedShowUris() && !forceSync) return@withContext false

            yield()
            var offset = 0
            var anyFetched = false
            val total = likedDao.getShowCount()

            while (true) {
                val ids = likedDao.getShowIdsWindow(limit = pageSize, offset = offset)
                if (ids.isEmpty()) break

                val uris = ids.map { "spotify:show:$it" }

                var attempt = 0
                var succeeded = false
                var backoff = initialBackoffMs

                while (attempt < maxRetries && !succeeded) {
                    try {
                        val fetched = showMetadataHelper.getShowsMetadata(uris)

                        if (fetched.isNotEmpty()) {
                            anyFetched = true
                        }

                        succeeded = true
                    } catch (e: Exception) {
                        attempt++
                        if (attempt >= maxRetries) {
                            Log.e(
                                TAG,
                                "Failed fetching metadata for liked shows (offset=$offset).",
                                e
                            )
                            return@withContext false
                        } else {
                            Log.w(
                                TAG,
                                "Transient failure fetching show metadata (offset=$offset), retrying in $backoff ms (attempt=$attempt).",
                                e
                            )
                            delay(backoff)
                            backoff = min(backoff * 2, 10_000L)
                        }
                    }
                }

                val processed = min(offset + pageSize, total)
                onProgress(processed, total)

                yield()
                delay(perPageDelayMs)
                offset += pageSize
            }

            Log.d(TAG, "syncLikedShows finished; anyFetched=$anyFetched")
            return@withContext true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.e(TAG, "syncLikedShows failed unexpectedly", t)
            return@withContext false
        }
    }

    suspend fun syncLikedShowUris(): Boolean {
        val lease = collectionSessions.requireCurrent()
        collectionSessions.ensureSource(lease, metadata.getCollectionSession())
        val remote = metadata.getSavedShowUris()
        collectionSessions.ensureSource(lease, metadata.getCollectionSession())
        val cached = likedDao.getLikedShowIds()

        if (remote.size == cached.size) {
            var allMatch = true
            for ((i, uri) in remote.withIndex()) {
                if (uri.length <= SHOW_SUBSTRING_OFFSET || uri.substring(SHOW_SUBSTRING_OFFSET) != cached[i]) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) return false
        }

        Log.d(TAG, "Liked shows changed (${cached.size} → ${remote.size}), resyncing")
        trackSyncMutex.withLock {
            db.withTransaction {
                ensureOwner(lease)
                likedDao.clearAllShows()
                val now = System.currentTimeMillis()
                remote.forEachIndexed { i, uri ->
                    likedDao.insertShow(
                        LikedShowEntity(
                            showId = uri.substring(SHOW_SUBSTRING_OFFSET),
                            position = i.toDouble(),
                            addedAt = now,
                        )
                    )
                }
                collectionSessions.ensureCurrent(lease)
            }
        }
        return true
    }

    fun observeLikedShowsWithDetails(): Flow<List<ShowEntity>> =
        likedDao.observeLikedShowsWithDetails()

    fun observeSearchLikedShows(query: String): Flow<List<ShowEntity>> =
        likedDao.observeSearchLikedShows(query)

    fun observeShowCount(): Flow<Int> = likedDao.observeShowCount()

    val likedShowCountState = likedDao.observeShowCount()
        .stateIn(scope, SharingStarted.Eagerly, 0)

    suspend fun isLikedShow(showId: String): Boolean = likedDao.containsShow(showId)

    suspend fun addLikedShow(showId: String) {
        val currentCount = likedDao.getLikedShowIds().size
        likedDao.insertShow(
            LikedShowEntity(
                showId = showId,
                position = currentCount.toDouble(),
                addedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun removeLikedShow(showId: String) {
        likedDao.deleteShow(showId)
    }

    suspend fun ensureShowWindowLoaded(offset: Int, size: Int) {
        val ids = likedDao.getShowIdsWindow(limit = size, offset = offset)
        if (ids.isNotEmpty()) {
            showMetadataHelper.getShowsMetadata(ids.map { "spotify:show:$it" })
        }
    }

    suspend fun getShowIndex(showUri: String): Int {
        val showId = showUri.substringAfterLast(":")
        val allIds = likedDao.getLikedShowIds()
        return allIds.indexOf(showId)
    }
}
