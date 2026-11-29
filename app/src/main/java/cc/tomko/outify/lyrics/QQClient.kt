package cc.tomko.outify.lyrics

import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** Word-synced QRC provider, used when TTML has no match. */
@Singleton
class QQClient @Inject constructor(
    @Named("lyrics") client: OkHttpClient,
) : BetterLyricsClient(client, "qq/getLyrics", "lyrics") {

    override fun parse(raw: String, query: LyricsQuery): Lyrics? =
        QRCParser.parse(
            qrc = raw,
            title = query.songName,
            artist = query.artistName,
            songDurationMs = query.durationMs,
        ).takeIf { it.lines.isNotEmpty() }
}
