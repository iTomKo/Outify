//! Link line for a library loaded by glibc's loader into Soloist: no start
//! files, no default libraries, and the soname Soloist (or glibc) looks for.
fn main() {
    println!("cargo:rerun-if-env-changed=SQ_GLIBC");
    let target = std::env::var("TARGET").unwrap_or_default();
    if !target.ends_with("-linux-gnu") {
        return;
    }
    for arg in [
        "--target=aarch64-linux-gnu",
        "-fuse-ld=lld",
        "-nostdlib",
        "-Wl,--no-undefined",
        "-Wl,-soname,libpulse.so.0",
    ] {
        println!("cargo:rustc-cdylib-link-arg={arg}");
    }
    // The patched libc.so.6 (built by buildSoloistRuntime.sh) to link against.
    let glibc = std::env::var("SQ_GLIBC").expect("SQ_GLIBC: path to the patched libc.so.6");
    println!("cargo:rustc-cdylib-link-arg={glibc}");
}
