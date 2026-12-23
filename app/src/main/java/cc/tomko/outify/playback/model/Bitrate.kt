package cc.tomko.outify.playback.model

enum class Bitrate {
    /** FLAC up to 24 bit: Spotify Soloist only; librespot plays 320 kbps then. */
    LOSSLESS,
    KBPS320,
    KBPS160,
    KBPS96,
}

fun Bitrate.getName() = when (this) {
    Bitrate.LOSSLESS -> "Lossless"
    Bitrate.KBPS320 -> "Very high"
    Bitrate.KBPS160 -> "High"
    Bitrate.KBPS96 -> "Normal"
}

/** For librespot, which has no lossless. */
fun Bitrate.getSpeed() = when (this) {
    Bitrate.LOSSLESS -> 320
    Bitrate.KBPS320 -> 320
    Bitrate.KBPS160 -> 160
    Bitrate.KBPS96 -> 96
}

/** Spotify's `audio.play_bitrate_enumeration`, for Soloist. */
fun Bitrate.soloistLevel() = when (this) {
    Bitrate.LOSSLESS -> 6
    Bitrate.KBPS320 -> 4
    Bitrate.KBPS160 -> 3
    Bitrate.KBPS96 -> 2
}
