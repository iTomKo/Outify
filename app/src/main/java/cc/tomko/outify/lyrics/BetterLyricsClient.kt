package cc.tomko.outify.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * Shared HTTP layer for the Better Lyrics provider endpoints.
 *
 * The provider endpoints wrap the raw document in a JSON object whose field
 * name depends on the endpoint (`ttml` on /getLyrics, `lyrics` on provider-
 * specific endpoints). Subclasses only need to parse that document.
 */
abstract class BetterLyricsClient(
    private val client: OkHttpClient,
    private val path: String,
    private val jsonField: String,
) : LyricsProvider {

    override suspend fun getLyrics(query: LyricsQuery): Lyrics? = withContext(Dispatchers.IO) {
        val raw = fetchRaw(query) ?: return@withContext null
        parse(raw, query)
    }

    protected abstract fun parse(raw: String, query: LyricsQuery): Lyrics?

    private fun fetchRaw(query: LyricsQuery): String? {
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("api.betterlyrics.org")
            .addPathSegments(path)
            .addQueryParameter("s", query.songName)
            .addQueryParameter("a", query.artistName)
            .addQueryParameter("al", query.albumName)
            .addQueryParameter("d", query.durationSec.toString())
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()

        return client.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) {
                throw IOException("Better Lyrics $path returned HTTP ${response.code}")
            }

            val body = response.body?.string()
                ?: throw IOException("Empty Better Lyrics response")
            JSONObject(body).optString(jsonField).takeIf { it.isNotBlank() }
        }
    }
}
