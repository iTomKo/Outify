package cc.tomko.outify.playback

import androidx.annotation.IntRange
import org.checkerframework.common.value.qual.ArrayLenRange
import org.jetbrains.annotations.Range

interface OfflineDownloadListener {
    fun onProgress(bytesWritten: Long, totalBytes: Long)
    fun onAudioKey(fileId: String, key: ByteArray): Boolean
}

object OfflineNative {
    @JvmStatic external fun nativeDownloadTrack(uri: String, bitrate: Int, listener: OfflineDownloadListener): String?
    @JvmStatic external fun nativeRemoveTrack(uri: String): Boolean
    @JvmStatic external fun nativeIsDownloaded(uri: String): Boolean
    @JvmStatic external fun nativeRegisterAudioKey(fileId: String, key: ByteArray): Boolean
    @JvmStatic external fun nativeListDownloads(): Array<String>
    @JvmStatic external fun nativeStorageBytes(): Long
}
