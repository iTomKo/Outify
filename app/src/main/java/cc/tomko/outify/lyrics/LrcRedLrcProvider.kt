package cc.tomko.outify.lyrics

import cc.tomko.outify.data.remote.LrcParser
import javax.inject.Inject
import javax.inject.Singleton

/** Line-synced LRC provider backed by lrc.red. */
@Singleton
class LrcRedLrcProvider @Inject constructor(
    private val lrcRed: LrcRedClient,
) : LyricsProvider {

    override suspend fun getLyrics(query: LyricsQuery): Lyrics? {
        val isrc = query.isrc ?: return null
        val raw = lrcRed.fetch(isrc, LrcRedClient.Format.LRC) ?: return null

        val lines = LrcParser.parseSynced(raw)
        if (lines.isEmpty()) return null

        return Lyrics(
            syncType = LyricsSyncType.LINE_SYNCED,
            lines = lines.map { line ->
                LyricLine(
                    startMs = line.timestampMs,
                    segments = listOf(
                        LyricSegment(
                            text = line.text,
                            startMs = line.timestampMs,
                            type = LyricSegmentType.WORD,
                        )
                    ),
                )
            },
            source = LyricsSource.LRC,
        )
    }
}
