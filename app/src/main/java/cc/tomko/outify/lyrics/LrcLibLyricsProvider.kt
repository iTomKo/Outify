package cc.tomko.outify.lyrics

import cc.tomko.outify.core.model.LyricLine as CoreLyricLine
import cc.tomko.outify.data.remote.LrcLibClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Line-synced LRCLIB results, exposed through the shared provider model. */
@Singleton
class LrcLibLyricsProvider @Inject constructor(
    private val lrcLibClient: LrcLibClient,
) : LyricsProvider {

    override suspend fun getLyrics(query: LyricsQuery): Lyrics? = withContext(Dispatchers.IO) {
        val track = query.track ?: return@withContext null
        val lines = lrcLibClient.getLyrics(track)
        if (lines.isEmpty()) return@withContext null

        Lyrics(
            syncType = LyricsSyncType.LINE_SYNCED,
            lines = lines.map(::toProviderLine),
            source = LyricsSource.LRCLIB,
        )
    }

    private fun toProviderLine(line: CoreLyricLine): LyricLine = LyricLine(
        startMs = line.timestampMs,
        segments = listOf(
            LyricSegment(
                text = line.text,
                startMs = line.timestampMs,
                type = LyricSegmentType.WORD,
            )
        ),
    )
}
