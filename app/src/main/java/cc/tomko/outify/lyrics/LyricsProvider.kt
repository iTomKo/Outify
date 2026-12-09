package cc.tomko.outify.lyrics

import cc.tomko.outify.core.model.LyricLine as CoreLyricLine
import cc.tomko.outify.core.model.Track
import kotlinx.serialization.Serializable

/** All inputs a provider might need, from Spotify track id to search metadata. */
data class LyricsQuery(
    val trackId: String? = null,
    val songName: String = "",
    val artistName: String = "",
    val albumName: String = "",
    val durationSec: Int = 0,
    val isrc: String? = null,
    val track: Track? = null,
) {
    val durationMs: Long get() = durationSec * 1000L
}

interface LyricsProvider {
    suspend fun getLyrics(query: LyricsQuery): Lyrics?
}

@Serializable
data class Lyrics(
    val syncType: LyricsSyncType,
    val lines: List<LyricLine>,
    val language: String? = null,
    val source: LyricsSource? = null
)

@Serializable
data class LyricLine(
    val startMs: Long,
    val endMs: Long? = null,
    val segments: List<LyricSegment>,
    val agent: String? = null,
) {
    val text: String
        get() = segments.joinToString("") { it.text }
}

/** One segment per line is line-synced, so it does not need the progressive renderer. */
fun Lyrics.hasTimedSegments(): Boolean =
    syncType != LyricsSyncType.NONE && lines.any { it.segments.size > 1 }

/** Flattens provider lines to the legacy line model used by static lyric views. */
fun Lyrics.toCoreLines(): List<CoreLyricLine> = lines.map { line ->
    CoreLyricLine(
        timestampMs = line.startMs,
        text = line.segments.filter { !it.isBackground }.joinToString("") { it.text },
    )
}

@Serializable
data class LyricSegment(
    val text: String,
    val startMs: Long,
    val endMs: Long? = null,
    val type: LyricSegmentType = LyricSegmentType.WORD,
    val isBackground: Boolean = false,
)

@Serializable
enum class LyricsSyncType {
    NONE,
    LINE_SYNCED,
    WORD_SYNCED,
    SYLLABLE_SYNCED
}

/** Ordered by preference: timed providers first, line-synced fallbacks last. */
@Serializable
enum class LyricsSource {
    TTML,
    LRC,
    SPOTIFY,
    LRCLIB
}

@Serializable
enum class LyricSegmentType {
    WORD,
    SYLLABLE
}
