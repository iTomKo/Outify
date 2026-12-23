# Playback through Spotify Soloist

## Why
Spotify no longer hands out the AES audio keys librespot needs to many accounts
(`error audio key 0 1`, see [librespot#1649](https://github.com/librespot-org/librespot/issues/1649)).
Every librespot based client is affected; there is no fix on librespot's side
short of circumventing Spotify's DRM, which Outify does not do.

[Spotify Soloist](https://developer.spotify.com/documentation/soloist) is
Spotify's own headless player for Linux, macOS and Windows. It uses Spotify's
regular playback stack and the user's personal Soloist API key, so it plays for
these accounts. Outify runs the official arm64 Linux build on the phone.

## How it works
- **Runtime** (`soloist/`, `buildSoloistRuntime.sh`): Debian's arm64 glibc,
  byte-patched for Android's app seccomp filter, ships as `libsq*.so` in the APK;
  the helpers around it are a Rust workspace in `soloist/`.
  `libsqlaunch` maps Soloist from a memfd (app data is not executable) and starts
  it under that glibc. `libsqpulse` is a minimal `libpulse.so.0` that hands the
  PCM to the app over a FIFO. This part is adapted from
  [Square](https://github.com/Lelonio/Square) (GPL-3.0); see `soloist/README.md`.
- **Soloist itself** is never bundled: the app downloads it from Spotify's CDN
  (`soloist-builds.spotifycdn.com`) and checks for a newer build daily (builds
  expire after about 90 days).
- **App side** (`cc.tomko.outify.soloist`):
  - `SoloistManager` starts and supervises the process (restart with backoff,
    expired builds, network changes), announces it over mDNS (NsdManager) for
    the one-time Spotify Connect sign-in and talks to Soloist's local WebSocket API.
  - `SoloistAudio` plays the PCM through an `AudioTrack` on the media stream,
    with audio focus and "becoming noisy" handling.
  - While Soloist is enabled it *is* this phone's Connect device: it uses
    Outify's Connect name, librespot's own device is registered hidden, and
    Outify plays contexts on it directly (`SpClient.playOnDevice`).
  - Volume: Soloist's Connect volume mirrors the phone's media volume. The
    volume keys act on the media stream at once; Spotify is told over the local
    WebSocket. The PCM is not scaled by Soloist's volume (`'V'` packets instead).

## Quality and normalization
Soloist follows Outify's own settings (Settings → Playback → Audio settings):
the bitrate choice, including **Lossless** (FLAC up to 24 bit where Spotify
has it; librespot plays 320 kbps then), and *Normalize audio*. Outify writes
Spotify's `audio.play_bitrate_enumeration` (2, 3, 4 or 6) and
`audio.normalize_v2` into Soloist's settings before it starts and restarts a
running Soloist when they change.

## Setup (in the app)
Settings → Playback → Spotify Soloist → *Setup guide*:
1. Create a Soloist API key on the Spotify for Developers dashboard (Premium).
2. Paste it into Outify.
3. Turn on Soloist (downloads about 35 MB from Spotify).
4. In the Spotify app on the phone, pick the Outify device once.

## Limits
- arm64 only: the runtime is built for arm64-v8a; 32-bit builds keep librespot only.
- Soloist requires the API key on its command line; it is only readable by the
  app's own processes (and root).
- When Spotify refuses librespot the audio key and Soloist is off, Outify now
  pauses and points to this setting instead of skipping through the whole
  context.
