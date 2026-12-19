package cc.tomko.outify.soloist

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Soloist itself, from Spotify's CDN. Spotify's binary may not be redistributed,
 * so it is fetched on the device; builds expire about ninety days after release,
 * so a newer one is looked for once a day.
 *
 * Adapted from Square (github.com/Lelonio/Square, GPL-3.0).
 */
object SoloistDownload {
    private const val TAG = "SoloistDownload"
    const val URL = "https://soloist-builds.spotifycdn.com/soloist_release_arm64.tar.gz"
    private const val CHECK_EVERY_MS = 24L * 60 * 60 * 1000

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("soloist_download", Context.MODE_PRIVATE)

    /**
     * Fetches the build when there is none, or when Spotify has a newer one.
     * Blocking. [onProgress] gets 0..1 (or null while the size is unknown).
     * Returns whether a binary is in place afterwards.
     */
    // Synchronized: the initial download, the daily check and an expired-build refresh share one temp file.
    @Synchronized
    fun fetch(context: Context, force: Boolean = false, onProgress: (Float?) -> Unit = {}): Boolean {
        val prefs = prefs(context)
        val binary = SoloistRuntime.binary(context)
        val have = binary.exists()
        if (have && !force && System.currentTimeMillis() - prefs.getLong("checked", 0) < CHECK_EVERY_MS) return true
        return try {
            val request = Request.Builder().url(URL).apply {
                val since = prefs.getString("last_modified", null)
                if (have && since != null) header("If-Modified-Since", since)
            }.build()
            client.newCall(request).execute().use { response ->
                prefs.edit().putLong("checked", System.currentTimeMillis()).apply()
                if (response.code == 304) return true
                if (!response.isSuccessful) error("HTTP ${response.code}")
                val body = response.body ?: error("empty answer")
                val total = body.contentLength().takeIf { it > 0 }
                val dir = SoloistRuntime.home(context).apply { mkdirs() }
                // A unique file per fetch: nothing else writes to it, and it is renamed in only when complete.
                dir.listFiles { f -> f.name.endsWith(".download") }?.forEach { it.delete() } // left by a killed process
                val tmp = File.createTempFile("soloist", ".download", dir)
                val counted = Counting(body.byteStream()) { read ->
                    onProgress(total?.let { (read.toFloat() / it).coerceIn(0f, 1f) })
                }
                try {
                    if (!untar(GZIPInputStream(counted), "soloist", tmp)) error("no soloist in the archive")
                    tmp.setReadable(true, true)
                    val digest = sha256(tmp)
                    if (!tmp.renameTo(binary)) error("could not put the binary in place")
                    prefs.edit().putString("sha256", digest).apply()
                } finally {
                    tmp.delete() // a no-op after the rename; removes a half-written file otherwise
                }
                prefs.edit().putString("last_modified", response.header("Last-Modified")).apply()
                Log.i(TAG, "Soloist downloaded (${binary.length()} bytes)")
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "download failed: $t")
            binary.exists()
        }
    }

    /**
     * Spotify publishes no digest for the build, so the SHA-256 of what was downloaded is kept
     * (trust on first use) and checked before every launch. A binary that no longer matches
     * (corrupted, or replaced by anything but [fetch]) is deleted, so the next start downloads it again.
     */
    @Synchronized
    fun verifyInstalled(context: Context): Boolean {
        val binary = SoloistRuntime.binary(context)
        if (!binary.exists()) return false
        val prefs = prefs(context)
        val actual = sha256(binary)
        val expected = prefs.getString("sha256", null)
        if (expected == null) { // installed by an earlier version: adopt it
            prefs.edit().putString("sha256", actual).apply()
            return true
        }
        if (expected == actual) return true
        Log.w(TAG, "Soloist binary does not match the downloaded one, removing it")
        binary.delete()
        prefs.edit().remove("sha256").remove("last_modified").apply()
        return false
    }

    /** Size and short digest of the installed binary, for the debug screen; null when none is installed. */
    fun installedSummary(context: Context): String? {
        val binary = SoloistRuntime.binary(context).takeIf { it.exists() } ?: return null
        val digest = prefs(context).getString("sha256", null)?.take(12) ?: "?"
        return "${binary.length()} bytes, sha256 $digest"
    }

    internal fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Copies the archive's entry named [name] (at its root, any leading ./) to [out]. */
    private fun untar(input: InputStream, name: String, out: File): Boolean {
        val header = ByteArray(512)
        input.use { tar ->
            while (true) {
                if (!readFully(tar, header)) return false
                if (header.all { it == 0.toByte() }) return false
                val entry = String(header, 0, 100).trimEnd('\u0000').removePrefix("./")
                val size = String(header, 124, 12).trim('\u0000', ' ').toLongOrNull(8) ?: 0
                val type = header[156].toInt().toChar()
                val padded = (size + 511) / 512 * 512
                if (entry == name && (type == '0' || type == '\u0000')) {
                    out.outputStream().use { file ->
                        var left = size
                        val buffer = ByteArray(1 shl 16)
                        while (left > 0) {
                            val n = tar.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (n < 0) return false
                            file.write(buffer, 0, n)
                            left -= n
                        }
                    }
                    return true
                }
                var skip = padded
                while (skip > 0) {
                    val n = tar.skip(skip)
                    if (n <= 0) {
                        if (tar.read() < 0) return false else skip--
                    } else skip -= n
                }
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var at = 0
        while (at < buffer.size) {
            val n = input.read(buffer, at, buffer.size - at)
            if (n < 0) return false
            at += n
        }
        return true
    }

    private class Counting(private val inner: InputStream, private val onRead: (Long) -> Unit) : InputStream() {
        private var read = 0L
        private var told = 0L
        override fun read(): Int = inner.read().also { if (it >= 0) count(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            inner.read(b, off, len).also { if (it > 0) count(it) }
        override fun close() = inner.close()
        private fun count(n: Int) {
            read += n
            if (read - told > 256 * 1024) {
                told = read
                onRead(read)
            }
        }
    }
}
