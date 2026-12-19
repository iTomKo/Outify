//! The byte patches that let Debian's arm64 glibc run under Android's app
//! seccomp filter (see ../README.md, "glibc patches").
//!
//!   sqpatch <dir with libsqld.so and libsqc.so>
//!
//! Every patch checks the bytes it replaces first, so a different build of
//! glibc fails here instead of being patched in the wrong place.
use std::path::Path;
use std::process::ExitCode;

/// svc #0
const SVC: &[u8] = &[0x01, 0x00, 0x00, 0xd4];
/// movn x0, #37 (-ENOSYS)
const ENOSYS: &[u8] = &[0xa0, 0x04, 0x80, 0x92];

type Edit = (usize, &'static [u8], &'static [u8]);

/// Android's app seccomp filter kills on set_robust_list, rseq, clone3 and
/// accept: those calls return -ENOSYS instead, so glibc falls back, and
/// accept becomes accept4.
const PATCHES: &[(&str, &[Edit])] = &[
    ("libsqld.so", &[(0x106f4, SVC, ENOSYS)]),
    (
        "libsqc.so",
        &[
            (0x85f4c, SVC, ENOSYS),
            (0xbfbc8, SVC, ENOSYS),
            (0xee2f0, SVC, ENOSYS),
            (0xf0369, b"\x19", b"\x1e"), // accept -> accept4
            // The resolver's configuration from the working directory.
            (0x166a80, b"/etc/resolv.conf", b"/proc/self/cwd/r"),
        ],
    ),
];

fn patch(dir: &Path, name: &str, edits: &[Edit]) -> Result<(), String> {
    let path = dir.join(name);
    let mut data = std::fs::read(&path).map_err(|e| format!("{}: {e}", path.display()))?;
    for &(at, old, new) in edits {
        assert_eq!(old.len(), new.len());
        if data.get(at..at + old.len()) != Some(old) {
            return Err(format!("{name}: unexpected bytes at {at:#x}"));
        }
        data[at..at + new.len()].copy_from_slice(new);
    }
    std::fs::write(&path, data).map_err(|e| format!("{}: {e}", path.display()))
}

fn main() -> ExitCode {
    let Some(dir) = std::env::args_os().nth(1) else {
        eprintln!("usage: sqpatch <dir>");
        return ExitCode::from(2);
    };
    for (name, edits) in PATCHES {
        if let Err(e) = patch(Path::new(&dir), name, edits) {
            eprintln!("sqpatch: {e}");
            return ExitCode::FAILURE;
        }
    }
    ExitCode::SUCCESS
}
