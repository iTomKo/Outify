package cc.tomko.outify.playback

import android.util.Log
import cc.tomko.outify.data.metadata.TrackMetadataHelper
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class OfflineDownloadState(
    val downloading: Boolean = false,
    val downloaded: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null,
)

@Singleton
class OfflineDownloadManager @Inject constructor(
    private val metadata: TrackMetadataHelper,
    private val audioKeyStore: OfflineAudioKeyStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableStates = MutableStateFlow<Map<String, OfflineDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, OfflineDownloadState>> = mutableStates.asStateFlow()

    fun state(uri: String): OfflineDownloadState = mutableStates.value[uri] ?: OfflineDownloadState()

    fun refresh(uri: String) {
        if (uri in mutableStates.value) return
        scope.launch {
            val downloaded = withContext(Dispatchers.IO) { OfflineNative.nativeIsDownloaded(uri) }
            if (downloaded) publish(uri, OfflineDownloadState(downloaded = true, progress = 1f))
            else publish(uri, OfflineDownloadState())
        }
    }

    fun toggle(uri: String) {
        if (state(uri).downloading) return
        if (state(uri).downloaded) remove(uri) else download(uri)
    }

    private fun download(uri: String) = scope.launch {
        publish(uri, OfflineDownloadState(downloading = true))
        try {
            // Persist full track/album/artist and variant metadata before the audio transfer.
            metadata.cacheTracks(listOf(uri))
            val response = withContext(Dispatchers.IO) {
                OfflineNative.nativeDownloadTrack(uri, object : OfflineDownloadListener {
                    override fun onProgress(bytesWritten: Long, totalBytes: Long) {
                        val progress = if (totalBytes <= 0) 0f else (bytesWritten.toFloat() / totalBytes).coerceIn(0f, 1f)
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
                withContext(Dispatchers.IO) { OfflineNative.nativeRemoveTrack(uri) }
                error("Native librespot must be rebuilt to securely store offline audio keys")
            }
            publish(uri, OfflineDownloadState(downloaded = true, progress = 1f))
        } catch (error: Exception) {
            Log.e("OfflineDownloads", "Download failed for $uri", error)
            publish(uri, OfflineDownloadState(error = error.message ?: "Download failed"))
        }
    }

    private fun remove(uri: String) = scope.launch {
        val removed = withContext(Dispatchers.IO) { OfflineNative.nativeRemoveTrack(uri) }
        publish(uri, if (removed) OfflineDownloadState() else OfflineDownloadState(error = "Could not remove download"))
    }

    private fun publish(uri: String, state: OfflineDownloadState) {
        mutableStates.value = mutableStates.value + (uri to state)
    }
}

val LocalOfflineDownloadManager = staticCompositionLocalOf<OfflineDownloadManager> {
    error("OfflineDownloadManager was not provided")
}
