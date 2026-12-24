package cc.tomko.outify.playback

import android.util.Log
import androidx.compose.runtime.staticCompositionLocalOf
import cc.tomko.outify.data.metadata.TrackMetadataHelper
import cc.tomko.outify.data.repository.SettingsRepository
import cc.tomko.outify.playback.model.getSpeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

data class OfflineDownloadState(
    val downloading: Boolean = false,
    val downloaded: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null,
    val queued: Boolean = false,
)

@Singleton
class OfflineDownloadManager @Inject constructor(
    private val metadata: TrackMetadataHelper,
    private val audioKeyStore: OfflineAudioKeyStore,
    private val settingsRepository: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = Semaphore(MAX_PARALLEL)
    private val mutableStates = MutableStateFlow<Map<String, OfflineDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, OfflineDownloadState>> = mutableStates.asStateFlow()

    private val mutableLimited = MutableStateFlow(false)
    val limited = mutableLimited.asStateFlow()

    private val mutableLikedBatch = MutableStateFlow<List<String>>(emptyList())
    val likedBatch = mutableLikedBatch.asStateFlow()

    fun state(uri: String): OfflineDownloadState = mutableStates.value[uri] ?: OfflineDownloadState()

    fun refresh(uri: String) {
        if (uri in mutableStates.value) return
        scope.launch {
            val downloaded = OfflineNative.nativeIsDownloaded(uri)
            val found = OfflineDownloadState(downloaded = downloaded, progress = if (downloaded) 1f else 0f)
            // Never overwrite a download that started while we were checking
            mutableStates.update { if (uri in it) it else it + (uri to found) }
        }
    }

    fun toggle(uri: String) {
        val current = state(uri)
        if (current.downloading) return
        if (current.downloaded) scope.launch { remove(uri) } else download(uri)
    }

    fun downloadAll(uris: List<String>) = uris.forEach(::download)

    fun downloadLiked(uris: List<String>) {
        mutableLikedBatch.value = uris
        downloadAll(uris)
    }

    private val jobs = ConcurrentHashMap<String, Job>()

    fun download(uri: String) {
        if (!claim(uri)) return
        jobs[uri] = scope.launch {
            slots.withPermit {
                // Skipping waiting the delay when we already have it downloaded
                if (state(uri).queued && OfflineNative.nativeIsDownloaded(uri)) {
                    publish(uri, OfflineDownloadState(downloaded = true, progress = 1f))
                    return@withPermit
                }

                var backoff = 30_000L
                var attempts = 0
                while (true) {
                    if (!start(uri)) return@withPermit // cancelled
                    transfer(uri)
                    if (state(uri).error?.contains("audio key") != true) break
                    if (++attempts == 3) {
                        stopQueue()
                        break
                    }
                    publish(uri, OfflineDownloadState(downloading = true, queued = true))
                    mutableLimited.value = true
                    try {
                        delay(backoff.milliseconds)
                    } finally {
                        mutableLimited.value = false
                    }
                    backoff *= 2
                }
                delay(500.milliseconds)
            }
        }
    }

    /** Atomically moves a track from queued to running. */
    private fun start(uri: String): Boolean {
        val before = mutableStates.getAndUpdate { all ->
            if (all[uri]?.queued == true) all + (uri to OfflineDownloadState(downloading = true))
            else all
        }
        return before[uri]?.queued == true
    }

    fun cancel(uris: Collection<String>) {
        val before = mutableStates.getAndUpdate { all ->
            all.filterNot { (uri, s) -> uri in uris && s.queued }
        }
        uris.filter { before[it]?.queued == true }.forEach { jobs.remove(it)?.cancel() }
    }

    fun cancelPending() = cancel(mutableStates.value.keys)

    private fun stopQueue() = mutableStates.update { all ->
        all.mapValues { (_, s) ->
            if (s.queued) OfflineDownloadState(error = "Spotify is limiting downloads. Try again later.")
            else s
        }
    }

    /** Atomically marks a track as queued, so it can't be started twice. */
    private fun claim(uri: String): Boolean {
        while (true) {
            val all = mutableStates.value
            val current = all[uri]
            if (current?.downloading == true || current?.downloaded == true) return false
            val queued = OfflineDownloadState(downloading = true, queued = true)
            if (mutableStates.compareAndSet(all, all + (uri to queued))) return true
        }
    }

    private suspend fun transfer(uri: String) {
        val bitrate = settingsRepository.offlineDownloadBitrate.first().getSpeed()

        try {
            if (OfflineNative.nativeIsDownloaded(uri)) {
                publish(uri, OfflineDownloadState(downloaded = true, progress = 1f))
                return
            }
            publish(uri, OfflineDownloadState(downloading = true))
            // Persist full track/album/artist and variant metadata before the audio transfer.
            metadata.cacheTracks(listOf(uri))
            val response = withContext(Dispatchers.IO) {
                OfflineNative.nativeDownloadTrack(uri, bitrate, object : OfflineDownloadListener {
                    private var lastPercent = 0

                    override fun onProgress(bytesWritten: Long, totalBytes: Long) {
                        if (totalBytes <= 0) return
                        val progress = (bytesWritten.toFloat() / totalBytes).coerceIn(0f, 1f)
                        val percent = (progress * 100).toInt()
                        if (percent == lastPercent) return // avoid flooding the UI
                        lastPercent = percent
                        publish(uri, OfflineDownloadState(downloading = true, progress = progress))
                    }

                    override fun onAudioKey(fileId: String, key: ByteArray): Boolean =
                        audioKeyStore.store(fileId, key)
                })
            } ?: error("Native download returned no result")
            if (!response.startsWith("ok:")) error(response.removePrefix("error:"))
            val fileId = response.removePrefix("ok:").substringBefore(':')
            if (!audioKeyStore.containsProtectedKey(fileId)) {
                // Fail closed with an older native library that still writes raw keys.
                OfflineNative.nativeRemoveTrack(uri)
                error("Native librespot must be rebuilt to securely store offline audio keys")
            }
            publish(uri, OfflineDownloadState(downloaded = true, progress = 1f))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e("OfflineDownloads", "Download failed for $uri", error)
            publish(uri, OfflineDownloadState(error = error.message ?: "Download failed"))
        }
    }

    suspend fun remove(uri: String) = withContext(Dispatchers.IO) {
        if (state(uri).downloading) return@withContext
        val removed = OfflineNative.nativeRemoveTrack(uri)
        publish(
            uri,
            if (removed) OfflineDownloadState()
            else OfflineDownloadState(downloaded = true, progress = 1f, error = "Could not remove download"),
        )
    }

    private fun publish(uri: String, state: OfflineDownloadState) {
        mutableStates.update { it + (uri to state) }
    }

    private companion object {
        const val MAX_PARALLEL = 1
    }
}

val LocalOfflineDownloadManager = staticCompositionLocalOf<OfflineDownloadManager> {
    error("OfflineDownloadManager was not provided")
}
