package cc.tomko.outify.data.repository

import cc.tomko.outify.core.model.Track
import cc.tomko.outify.lyrics.Lyrics as ProviderLyrics
import cc.tomko.outify.lyrics.LrcLibLyricsProvider
import cc.tomko.outify.lyrics.LrcRedLrcProvider
import cc.tomko.outify.lyrics.LyricsProvider
import cc.tomko.outify.lyrics.LyricsQuery
import cc.tomko.outify.lyrics.LyricsSource
import cc.tomko.outify.lyrics.SpotifyLyricsProvider
import cc.tomko.outify.lyrics.TTMLClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

class PlayerRepository @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val ttmlClient: TTMLClient,
    private val lrcRedLrcProvider: LrcRedLrcProvider,
    private val spotifyLyricsProvider: SpotifyLyricsProvider,
    private val lrcLibLyricsProvider: LrcLibLyricsProvider,
) {
    /**
     * Single lyrics entry point. lrc.red provides TTML (syllable) and LRC (line)
     * lyrics; Spotify and LRCLIB are line-synced fallbacks. The first provider
     * with usable lines wins.
     */
    suspend fun getLyrics(track: Track?, timeoutMs: Long = 2000L): ProviderLyrics? {
        val query = track?.toLyricsQuery() ?: return null

        val result = resolveLyrics(providers().values.toList(), query, timeoutMs)
        if (result != null) println("ProviderLyrics(${result.source}): $result")
        return result
    }

    /** Fetches one specific source, or null when it is disabled, fails or has no lines. */
    suspend fun getLyricsFrom(
        source: LyricsSource,
        track: Track?,
        timeoutMs: Long = 2000L,
    ): ProviderLyrics? {
        val query = track?.toLyricsQuery() ?: return null
        val provider = providers()[source] ?: return null
        return fetchFromProvider(provider, query, timeoutMs)
    }

    /** Providers in preference order. LRCLIB only participates when the fallback is enabled. */
    private suspend fun providers(): Map<LyricsSource, LyricsProvider> = buildMap {
        put(LyricsSource.TTML, ttmlClient)
        put(LyricsSource.LRC, lrcRedLrcProvider)
        put(LyricsSource.SPOTIFY, spotifyLyricsProvider)
        if (settingsRepository.lyricsFallbackEnabled.first()) {
            put(LyricsSource.LRCLIB, lrcLibLyricsProvider)
        }
    }

    @Deprecated("Use getLyrics; all providers are unified now.", ReplaceWith("getLyrics(track, timeoutMs)"))
    suspend fun getSyncedLyrics(track: Track?, timeoutMs: Long = 2000L): ProviderLyrics? =
        getLyrics(track, timeoutMs)
}

private fun Track.toLyricsQuery() = LyricsQuery(
    trackId = id,
    songName = name,
    artistName = artists.firstOrNull()?.name.orEmpty(),
    albumName = album?.name.orEmpty(),
    durationSec = (duration / 1000).toInt(),
    isrc = isrc,
    track = this,
)

private suspend fun fetchFromProvider(
    provider: LyricsProvider,
    query: LyricsQuery,
    timeoutMs: Long,
): ProviderLyrics? = try {
    withTimeoutOrNull(timeoutMs) { provider.getLyrics(query) }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    e.printStackTrace()
    null
}

/** Tries providers in priority order, moving on when one times out or has no lines. */
internal suspend fun resolveLyrics(
    providers: List<LyricsProvider>,
    query: LyricsQuery,
    timeoutMs: Long,
): ProviderLyrics? {
    for (provider in providers) {
        val result = fetchFromProvider(provider, query, timeoutMs)
        if (result != null && result.lines.isNotEmpty()) return result
    }
    return null
}
