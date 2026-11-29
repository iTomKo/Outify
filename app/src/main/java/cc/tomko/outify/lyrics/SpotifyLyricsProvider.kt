package cc.tomko.outify.lyrics

import cc.tomko.outify.core.SpClient
import cc.tomko.outify.core.model.LyricsResponse as SpotifyLyricsResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** Spotify's own line-synced lyrics, exposed through the shared provider model. */
@Singleton
class SpotifyLyricsProvider @Inject constructor(
    private val spClient: SpClient,
    private val json: Json,
) : LyricsProvider {

    override suspend fun getLyrics(query: LyricsQuery): Lyrics? = withContext(Dispatchers.IO) {
        val trackId = query.trackId ?: return@withContext null
        val raw = spClient.getLyrics(trackId)
        if (raw.isNullOrBlank()) return@withContext null

        try {
            parseSpotifyLyrics(raw, json)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}

/** Pure parser so Spotify's response shape can be tested without JNI. */
internal fun parseSpotifyLyrics(raw: String, json: Json): Lyrics? {
    val response = json.decodeFromString<SpotifyLyricsResponse>(raw)
    val lines = response.lyrics.lines.mapNotNull { line ->
        val startMs = line.startTimeMs.toLongOrNull() ?: return@mapNotNull null
        if (line.words.isBlank()) return@mapNotNull null
        val endMs = line.endTimeMs?.toLongOrNull()

        LyricLine(
            startMs = startMs,
            endMs = endMs,
            segments = listOf(
                LyricSegment(
                    text = line.words,
                    startMs = startMs,
                    endMs = endMs,
                    type = LyricSegmentType.WORD,
                )
            ),
        )
    }

    return Lyrics(
        syncType = LyricsSyncType.LINE_SYNCED,
        lines = lines,
        source = LyricsSource.SPOTIFY,
    ).takeIf { it.lines.isNotEmpty() }
}
