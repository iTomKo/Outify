> Adapted for Outify from [Square](https://github.com/Lelonio/Square) by Lelonio
> (GPL-3.0, like Outify). Names below (SoloistRuntime, SoloistAudio, "Square") refer to
> Square; in Outify the counterparts live in `app/src/main/java/cc/tomko/outify/soloist/`.
> Outify's changes: the libpulse sends the stream volume as a `'V'` packet instead of scaling
> the PCM (the app applies it at the output), `buildSoloistRuntime.sh` rebuilds and
> checks the whole runtime, and the native helpers, written in C in Square, are rewritten
> in Rust (a Cargo workspace here). See also `docs/SOLOIST.md`.

# Soloist on Android

Spotify's Soloist (the official Linux arm64 player, from
soloist-builds.spotifycdn.com) run inside the app as this phone's player, in
place of librespot. librespot stays as the fallback and for downloads.

Nothing here reimplements Spotify's DRM: the official binary runs as is, under
its own glibc, and these pieces only adapt the process to Android.

## Runtime layout

The app targets API 35, so nothing in its data directory may be executed or
mapped as code. The runtime therefore ships as native libraries, extracted at
install into the native library dir (`useLegacyPackaging`), from
`app/src/soloist/jniLibs/arm64-v8a`:

    libsqlaunch.so    launch/ (crate sqlaunch), an Android executable
    libsqld.so        glibc 2.41's ld-linux-aarch64.so.1, patched (below)
    libsqc.so         libc.so.6, patched
    libsqm, libsqpthread, libsqdl, libsqrt, libsqgcc, libsqatomic
    libsqpulse.so     pulse/ (crate sqpulse, libpulse.so.0)
    libsqaudit.so     audit/ (crate sqaudit, LD_AUDIT)
    libsqguard.so     guard/ (crate sqguard, LD_PRELOAD)

`SoloistRuntime` keeps in `filesDir/soloist`:

    soloist   the official binary, downloaded from Spotify's CDN
    key       the user's Soloist key (never committed)
    lib/      links under glibc's names (libc.so.6, ...) to the libraries above
    ca.pem    Android's trusted roots, as one bundle
    r         resolv.conf written from the active network's DNS
    data/, cache/

and runs

    libsqlaunch.so soloist libsqld.so --library-path lib @BIN <soloist args>

The launcher copies the binary into a memfd (mappable as code, as ART's JIT
cache is), maps its segments from that descriptor and the loader's from its
file, lays out a stack (arguments, environment, auxiliary vector) as the kernel
would, and enters the loader, which finds the program already mapped; the
library path goes in `LD_LIBRARY_PATH`. Android 17 refuses an app any open of
a memory file by path, so the loader is no longer run on `/proc/self/fd/N`;
that remains the fallback where the mapping itself is refused.
glibc's `LD_PRELOAD` and `LD_AUDIT` are passed as `SQ_LD_PRELOAD` and
`SQ_LD_AUDIT`, which the launcher renames just before the exec, so Android's
own linker, which starts the launcher, does not act on them. `guard` takes
`LD_PRELOAD`, `LD_AUDIT` and `LD_LIBRARY_PATH` out of the environment again once
glibc has read them, and the launcher leaves `SQ_BIN`, `SQ_LOADER` and
`SQ_LIBRARY_PATH` there: Soloist starts its Crashpad handler by running
`/proc/self/exe`, which is the launcher, and the launcher builds the same line
again for it, with the helper's arguments after `@BIN`. Before, Android's
linker loaded glibc's libc for that run and failed (`cannot find
verneed/verdef ... "_res"`). The Crashpad handler itself
(`--type=crashpad-handler`) is not started: it would upload minidumps of
Soloist's memory to `soloist-crashdump.spotify.com`, and Soloist runs on
without it.

Environment: `GLIBC_TUNABLES=glibc.pthread.rseq=0`, `SSL_CERT_FILE`, `HOME`,
`TMPDIR`, and for the audio `SQUARE_PCM_FIFO`, `SQUARE_XFADE_MS`,
`SQUARE_XFADE_MAX_MS`, `SQUARE_XFADE_FLAG`, `SQUARE_XFADE_CONF`.

## glibc patches

The app sandbox's seccomp filter kills the process (SIGSYS) on
`set_robust_list` (99), `rseq` (293), `clone3` (435) and `accept` (202).

- `svc #0` replaced by `movn x0, #37` (returns -ENOSYS, so glibc falls back) in
  ld.so at 0x106f4 and in libc at 0xee2f0, 0x85f4c, 0xbfbc8.
- `accept` made `accept4`: `mov x6, #0xca` to `#0xf2` in libc at 0xf0368.
- The string `/etc/resolv.conf` in libc replaced by `/proc/self/cwd/r`.
- rseq off through the tunable above.

`audit` catches any other SIGSYS, logs `SQSECCOMP syscall=N` and returns
-ENOSYS; `guard` keeps that handler from being replaced and SIGSYS from being
blocked.

## Audio

Soloist dlopens libpulse. `pulse` is a libpulse with only what Soloist calls:
a threaded mainloop, a context and playback streams. Each stream's PCM goes to
Square over a FIFO as packets (`SQPC`, a type, three bytes of padding, a
little-endian length, the payload):

    H  format: u32 rate, u32 channels, u32 encoding (1 s16, 2 float)
    A  interleaved PCM in that encoding
    P  pause    R  resume    F  flush
    N  the song after a dissolve is first heard
    L  u32 ms of music given by Soloist and not yet heard, five times a second

`SoloistAudio` reads them into Square's own AudioOutput, so the equaliser,
karaoke, reverb, speed and pitch apply. Crossfades are made here: Square writes
the dissolve length to the `SQUARE_XFADE_FLAG` file before a skip, and the
stream keeps what was ahead of the old song to fade under the new one.
`SQUARE_XFADE_CONF` names a file (`<ms kept ahead> <dissolve ms>`) read again
each second, so a change of the crossfade or skip fade needs no new run of
Soloist; the environment's values stand until it exists.

Soloist announces a song when it decodes it, as far ahead of the music as the
stream keeps (`L`): the player shows it once that much has been heard, and its
position runs from the music written to the output, not from the clock.

Soloist makes its own crossfade when the account's playback settings on
Spotify's side say so (`getAudioTransition: crossfade` in its log); nothing
here turns it off, and Square then makes none of its own over it.

Teardown: jobs still queued for a stream or a context are taken out when it is
let go of, and mainloops and contexts are not freed (a stream let go of after
them still reaches them); freed memory read there crashed Soloist (SIGSEGV)
whenever playback moved to another device.

## Limitations and what is missing for a full client

While Soloist is enabled it *is* the phone's Connect device and librespot's own
device is hidden, so every playback feature has to be routed to Soloist
(`SpircWrapper`: `loadOnSoloist`, `queueOnSoloist`, `routeRemote`). Hidden
librespot is never edited or activated for them.

Done:

- Start a context or track (`SpClient.playOnDevice`), transport commands,
  volume, seek, shuffle and repeat (Connect commands to the Soloist device).
- Add to queue (`SpClient.addToQueueOnDevice`, the `add_to_queue` Connect
  command with a `provider: queue` track).

Jams: while this account is in a Jam, `addToQueue`, `playNext` and `setQueue`
add the tracks to the Jam's queue (`JamClient.addToQueue`, a
`POST /social-connect/v2/sessions/<id>/commands/from/<device>` with an
`add_to_queue` command, as guests may do). Removing or reordering other
people's tracks is not implemented: how Spotify allows it (and what the host's
"let others change what's playing" setting does) is not documented, and the
endpoint is unofficial. The body shape is taken from a third-party client
(Starless) and is untested here.

Known gaps, in the order they would matter:

1. **Play next.** Connect has no "insert at front" without the queue's current
   revision (`set_queue` needs `queue_revision`, `next_tracks`, `prev_tracks`),
   which Outify does not read from the Soloist device. Play next therefore
   appends after the tracks already queued. To fix it: read the device's queue
   and revision from the Connect state, then send `set_queue`.
2. **Replace or reorder the queue.** `setQueue` (saved queues) appends the
   tracks after the playing one instead of replacing the queue, for the same
   reason as above. Removing a queued track is not possible either.
3. **Reading the Soloist queue.** The queue sheet and "next tracks" read
   librespot's state, which is empty while Soloist plays. They need the queue
   from the Connect state of the Soloist device.
4. **Local files.** `localLoad` is refused: Soloist cannot play local files.
5. **Errors.** Queue commands are fire-and-forget on a background thread; a
   refused command is only reported as a toast.
6. **Not run on a device.** The Connect payloads follow the `add_to_queue` shape
   Spotify's own clients send, and are covered by unit tests of the JSON built,
   but have not been checked against Spotify's servers for every account type.

## Security model

Soloist is Spotify's own binary, run as a child process of Outify. What that
means, so it can be weighed:

- **Origin.** It is downloaded on the device from Spotify's CDN over HTTPS
  (`SoloistDownload`). Spotify publishes no digest or signature for it (every
  common checksum/signature name next to the archive answers 404; the CDN only
  exposes an ETag, which is no proof of origin). Outify therefore keeps the
  SHA-256 of what it downloaded (trust on first use) and checks it before every
  launch; a binary that no longer matches is deleted and fetched again. This
  catches corruption and tampering with the file on disk, not a bad build from
  the CDN itself.
- **Privileges.** It runs under Outify's own UID, so it can read everything
  Outify can in its private storage, and Android offers no per-process sandbox
  for a child process of an app. It is opt-in (disabled until the user enables
  it and enters their own API key), arm64 only, started with the key passed on
  stdin, and `soloist/` is excluded from backups. A compromised Soloist build
  would still have app-level access; limiting that further would need a
  syscall/filesystem sandbox (e.g. Landlock) that is not implemented.
- **Local WebSocket.** Soloist's control socket listens on `127.0.0.1` on a
  random port without authentication, so another app on the device could
  connect to it.
- **What the native helpers are for.** They are compatibility layers, not
  hardening: glibc (Soloist is a glibc binary and Android has none), `libsqpulse`
  (Soloist loads libpulse, which Android does not have), and `libsqaudit` /
  `libsqguard` (handle the SIGSYS that Android's app seccomp filter raises for
  syscalls glibc makes). `libsqlaunch` maps the binary from a memfd, since an
  app may not execute files from its data directory. None of them can be left
  out while Soloist runs, but none of them is built unless Soloist is.

## Building

`../buildSoloistRuntime.sh` does all of it. The pieces are one Cargo workspace
(its own, outside `rust/`, whose lints forbid `unsafe`), built with the NDK's
clang as linker:

| Crate | Output | Target | Notes |
|---|---|---|---|
| `launch` | `libsqlaunch.so` | `aarch64-linux-android` | std, runs under Android's linker |
| `pulse` | `libsqpulse.so` | `aarch64-unknown-linux-gnu` | `no_std` + `alloc` over glibc's malloc; links only the patched `libc.so.6` |
| `audit` | `libsqaudit.so` | `aarch64-unknown-linux-gnu` | `no_std`, no libc at all (raw system calls) |
| `guard` | `libsqguard.so` | `aarch64-unknown-linux-gnu` | `no_std`, links only the patched `libc.so.6` |
| `patch` | `sqpatch` | host | applies and checks the glibc byte patches above |

By hand (`B=$ANDROID_SDK_ROOT/ndk/<version>/toolchains/llvm/prebuilt/linux-x86_64/bin`):

    CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$B/aarch64-linux-android26-clang \
      cargo build --release -p sqlaunch --target aarch64-linux-android

    CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER=$B/clang SQ_GLIBC=<patched libc.so.6> \
      cargo build --release -p sqpulse -p sqaudit -p sqguard --target aarch64-unknown-linux-gnu

The glibc-side link lines (`-nostdlib`, sonames, `--no-undefined`, the patched
libc) come from each crate's `build.rs`. The libc crate is not used there: it
would put `-lc -lm -lrt -lpthread` on the line and find the build machine's.

## Licences

- `libsqld.so`, `libsqc.so`, `libsqm.so`, `libsqpthread.so`, `libsqdl.so`,
  `libsqrt.so`: the GNU C Library from Debian's `glibc 2.41-12+deb13u5`
  (arm64), under the LGPL-2.1-or-later. Its source is Debian's source package
  of that version (`apt-get source glibc=2.41-12+deb13u5`, or
  snapshot.debian.org); the only changes are the byte patches listed under
  "glibc patches" above, applied to the built ld.so and libc.so.6.
- `libsqgcc.so`, `libsqatomic.so`: libgcc_s and libatomic from the same Debian
  release, under the GPL-3.0 with the GCC Runtime Library Exception.
- `pulse`, `audit`, `guard`, `launch`: Square's own (there in C), rewritten in Rust for
  Outify; GPL-3.0.
- Soloist itself is Spotify's: never redistributed here, downloaded from
  Spotify's CDN on the user's device, and used with the user's own key under
  Spotify's terms for Soloist.
