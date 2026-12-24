package cc.tomko.outify.playback

interface OfflineDownloadListener {
    fun onProgress(bytesWritten: Long, totalBytes: Long)
    fun onAudioKey(fileId: String, key: ByteArray): Boolean
}

object OfflineNative {
    @JvmStatic external fun nativeDownloadTrack(uri: String, listener: OfflineDownloadListener): String?
    @JvmStatic external fun nativeRemoveTrack(uri: String): Boolean
    @JvmStatic external fun nativeIsDownloaded(uri: String): Boolean
    @JvmStatic external fun nativeRegisterAudioKey(fileId: String, key: ByteArray): Boolean
}
