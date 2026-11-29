package cc.tomko.outify.lyrics

import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** Syllable-synced TTML provider. */
@Singleton
class TTMLClient @Inject constructor(
    @Named("lyrics") client: OkHttpClient,
) : BetterLyricsClient(client, "ttml/getLyrics", "lyrics") {

    override fun parse(raw: String, query: LyricsQuery): Lyrics? {
        val parsed = TTMLParser.parse(raw)
        println("TTMLLyrics: $parsed")
        return parsed.toLyrics().takeIf { it.lines.isNotEmpty() }
    }
}
