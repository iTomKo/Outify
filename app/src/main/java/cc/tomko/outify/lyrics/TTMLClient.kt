package cc.tomko.outify.lyrics

import javax.inject.Inject
import javax.inject.Singleton

/** Syllable-synced TTML provider backed by lrc.red. */
@Singleton
class TTMLClient @Inject constructor(
    private val lrcRed: LrcRedClient,
) : LyricsProvider {

    override suspend fun getLyrics(query: LyricsQuery): Lyrics? {
        val isrc = query.isrc ?: return null
        val raw = lrcRed.fetch(isrc, LrcRedClient.Format.TTML) ?: return null
        return TTMLParser.parse(raw).toLyrics().takeIf { it.lines.isNotEmpty() }
    }
}
