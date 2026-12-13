#!/usr/bin/env bash
# Builds the runtime that lets Spotify's official Soloist player run inside the
# app (see soloist/README.md). Output: app/src/main/jniLibs/arm64-v8a/libsq*.so
#
#  - glibc, libgcc_s and libatomic are Debian trixie's arm64 builds, fetched from
#    snapshot.debian.org (checked by SHA-1) and byte-patched as documented in
#    soloist/README.md; the results are checked against known SHA-256 sums.
#  - libsqlaunch, libsqpulse, libsqaudit and libsqguard are built from soloist/.
#
# Soloist itself is never bundled: the app downloads it from Spotify's CDN and
# runs it with the user's own Soloist API key.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")" && pwd)
OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
WORK="$ROOT/soloist/build"
NDK_VERSION="29.0.13113456"
: "${ANDROID_SDK_ROOT:?ANDROID_SDK_ROOT is not set}"
NDK="${ANDROID_NDK:-$ANDROID_SDK_ROOT/ndk/$NDK_VERSION}"
B="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$B/clang" ] || { echo "NDK clang not found in $B"; exit 1; }

mkdir -p "$WORK" "$OUT"
cd "$WORK"

fetch() { # name sha1
    local name=$1 sha1=$2
    if [ ! -f "$name.deb" ] || [ "$(sha1sum "$name.deb" | cut -d' ' -f1)" != "$sha1" ]; then
        curl -fsSL -o "$name.deb" "https://snapshot.debian.org/file/$sha1"
    fi
    [ "$(sha1sum "$name.deb" | cut -d' ' -f1)" = "$sha1" ] || { echo "checksum mismatch: $name"; exit 1; }
    rm -rf "x-$name" && mkdir "x-$name"
    (cd "x-$name" && ar x "../$name.deb" && tar xf data.tar.*)
}

fetch libc6 0211eeeed5b5ca90c8c47ed06e22e557a82795d2      # glibc 2.41-12+deb13u5
fetch libgcc-s1 8f3629cf95590aa5492ea87bbfd3ae785c99ebf3  # gcc 14.2.0-19
fetch libatomic1 1c253948664b91d1351b0fe793a8528d75369561 # gcc 14.2.0-19

G="x-libc6/usr/lib/aarch64-linux-gnu"
cp "$G/ld-linux-aarch64.so.1" "$OUT/libsqld.so"
cp "$G/libc.so.6" "$OUT/libsqc.so"
cp "$G/libm.so.6" "$OUT/libsqm.so"
cp "$G/libpthread.so.0" "$OUT/libsqpthread.so"
cp "$G/libdl.so.2" "$OUT/libsqdl.so"
cp "$G/librt.so.1" "$OUT/libsqrt.so"
cp x-libgcc-s1/usr/lib/aarch64-linux-gnu/libgcc_s.so.1 "$OUT/libsqgcc.so"
cp x-libatomic1/usr/lib/aarch64-linux-gnu/libatomic.so.1.2.0 "$OUT/libsqatomic.so"

python3 - "$OUT" <<'EOF'
import sys
out = sys.argv[1]
SVC = bytes.fromhex("010000d4")     # svc #0
ENOSYS = bytes.fromhex("a0048092")  # movn x0, #37 (-ENOSYS)
def patch(name, edits):
    path = f"{out}/{name}"
    data = bytearray(open(path, "rb").read())
    for off, old, new in edits:
        assert data[off:off + len(old)] == old, (name, hex(off))
        data[off:off + len(new)] = new
    open(path, "wb").write(data)
# Android's app seccomp filter kills on set_robust_list, rseq, clone3, accept.
patch("libsqld.so", [(0x106f4, SVC, ENOSYS)])
patch("libsqc.so", [
    (0x85f4c, SVC, ENOSYS), (0xbfbc8, SVC, ENOSYS), (0xee2f0, SVC, ENOSYS),
    (0xf0369, b"\x19", b"\x1e"),                            # accept -> accept4
    (0x166a80, b"/etc/resolv.conf", b"/proc/self/cwd/r"),   # resolver config in the working dir
])
EOF

# The patched libc to link against.
mkdir -p lib && cp "$OUT/libsqc.so" lib/libc.so.6

"$B/clang" --target=aarch64-linux-android26 -O2 -o "$OUT/libsqlaunch.so" "$ROOT/soloist/launch/launch.c"
"$B/clang" --target=aarch64-linux-gnu -fPIC -shared -nostdlib -O2 \
    -fvisibility=hidden -fno-stack-protector -fuse-ld=lld \
    -Wl,-soname,libpulse.so.0 -Wl,--no-undefined \
    -o "$OUT/libsqpulse.so" "$ROOT/soloist/pulse/pulse.c" lib/libc.so.6
"$B/clang" --target=aarch64-linux-gnu -fPIC -shared -nostdlib -O2 \
    -fno-stack-protector -fuse-ld=lld -Wl,-soname,libsqaudit.so \
    -o "$OUT/libsqaudit.so" "$ROOT/soloist/seccomp/audit.c"
"$B/clang" --target=aarch64-linux-gnu -fPIC -shared -nostdlib -O2 \
    -fvisibility=hidden -fno-stack-protector -fuse-ld=lld \
    -Wl,-soname,libsqguard.so -o "$OUT/libsqguard.so" "$ROOT/soloist/seccomp/guard.c" lib/libc.so.6

sha256sum -c <<EOF
6465c95aef505776652e9caf582d54c67b8e6314ae5a26973bd188b8f5d56c8e  $OUT/libsqatomic.so
c56d90fb403146ec0a7302572fbc8a0f187f31ea5db1245803b458f4974cab26  $OUT/libsqc.so
8023ba7cb6ecabb57d1910ecd24ce347cba5653d1b547d9c7950301ed59716ca  $OUT/libsqdl.so
9a146967dc38c3820c5dc21c3209812655f66b6551264072b187bd0e787947e0  $OUT/libsqgcc.so
97a18c8e2e08769a40107c2457a2d608e590d1de579df89ba2e311df9bb90b1f  $OUT/libsqld.so
a8afb2d1f4a0c5e14c0fc82f794ec839eafe29738907aa92895410f57630bbe2  $OUT/libsqm.so
b4f0bcbb029e42861545757592356a490d87ef42cfa8a7f2d4295846e42698b5  $OUT/libsqpthread.so
a4b07c4b8bf45da4ec97170e6cd15097c42af1f94124a9ab251551a9a0a79556  $OUT/libsqrt.so
EOF
echo "Soloist runtime ready in $OUT"
