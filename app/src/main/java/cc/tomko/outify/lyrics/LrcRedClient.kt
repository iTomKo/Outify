package cc.tomko.outify.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * HTTP client for lrc.red.
 */
@Singleton
class LrcRedClient @Inject constructor(
    @Named("lyrics") private val client: OkHttpClient,
) {
    enum class Format(val extension: String) {
        TTML("ttml"),
        LRC("lrc"),
    }

    /** Returns the raw document, or `null` when lrc.red has no lyrics for the ISRC. */
    suspend fun fetch(isrc: String, format: Format): String? = withContext(Dispatchers.IO) {
        val normalizedIsrc = isrc.trim().uppercase()
        if (normalizedIsrc.isEmpty()) return@withContext null

        val url = HttpUrl.Builder()
            .scheme("https")
            .host(HOST)
            .addPathSegment("s")
            .addPathSegment("$normalizedIsrc.${format.extension}")
            .build()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) {
                throw IOException("lrc.red ${format.extension} returned HTTP ${response.code}")
            }

            response.body?.string()?.takeIf { it.isNotBlank() }
        }
    }

    private companion object {
        const val HOST = "lrc.red"
        const val USER_AGENT = "Outify"
    }
}
