//! Starts Soloist on Android for an app targeting API 29 and later.
//!
//! Such an app may not execute, or map as code, any file in its own data
//! directory, and Soloist is downloaded there. It may execute what the APK
//! installed in its native library directory (this launcher and glibc's
//! loader among them) and map anonymous memory files as code, as ART's JIT
//! does. So the binary is copied into a memfd here.
//!
//!   libsqlaunch.so <binary> <loader> [--library-path <dir>] @BIN [args...]
//!
//! Then, as the kernel would for an executable with glibc's loader as its
//! interpreter: Soloist's segments are mapped from the memfd, the loader's
//! from its file, a stack is laid out with the program's arguments,
//! environment and auxiliary vector, and the loader is entered. It finds the
//! program already in memory and carries on from there as after any exec.
//!
//! Not the loader run on "/proc/self/fd/N", as this did first: that has the
//! loader open the memfd again by its path, and Android 17 refuses an app any
//! open of a memory file (avc: denied { open } ... appdomain_tmpfs). Mapping
//! the descriptor already held needs no open. Where the mapping is refused
//! the old way is tried, which older Android allows.
//!
//! glibc's LD_PRELOAD and LD_AUDIT come as SQ_LD_PRELOAD and SQ_LD_AUDIT:
//! under their own names Android's linker, which starts this launcher, would
//! try to load them. They get their names back just before the loader runs.

#[cfg(not(all(target_arch = "aarch64", target_os = "android")))]
compile_error!("libsqlaunch is built for aarch64-linux-android only");

use std::ffi::{CStr, CString, OsString, c_char};
use std::fs::File;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::FileExt;
use std::process::exit;

unsafe extern "C" {
    static environ: *const *const c_char;
}

const PT_LOAD: u32 = 1;
const PT_PHDR: u32 = 6;
const ET_EXEC: u16 = 2;
const PF_X: u32 = 1;
const PF_W: u32 = 2;
const PF_R: u32 = 4;
const PHDR_SIZE: usize = 56;

// The auxiliary vector's keys (linux/auxvec.h).
const AT_NULL: u64 = 0;
const AT_PHDR: u64 = 3;
const AT_PHENT: u64 = 4;
const AT_PHNUM: u64 = 5;
const AT_PAGESZ: u64 = 6;
const AT_BASE: u64 = 7;
const AT_FLAGS: u64 = 8;
const AT_ENTRY: u64 = 9;
const AT_UID: u64 = 11;
const AT_EUID: u64 = 12;
const AT_GID: u64 = 13;
const AT_EGID: u64 = 14;
const AT_PLATFORM: u64 = 15;
const AT_HWCAP: u64 = 16;
const AT_CLKTCK: u64 = 17;
const AT_SECURE: u64 = 23;
const AT_RANDOM: u64 = 25;
const AT_HWCAP2: u64 = 26;
const AT_EXECFN: u64 = 31;
const AT_SYSINFO_EHDR: u64 = 33;
const AT_MINSIGSTKSZ: u64 = 51;

/// One program header, as far as it matters here.
struct Phdr {
    kind: u32,
    flags: u32,
    offset: u64,
    vaddr: u64,
    filesz: u64,
    memsz: u64,
}

/// One ELF file, mapped.
struct Image {
    /// What its addresses are moved by.
    bias: usize,
    /// Where it starts, moved.
    entry: usize,
    /// Its program headers, in memory.
    phdr: usize,
    phnum: usize,
}

fn u16_at(b: &[u8], at: usize) -> u16 {
    u16::from_le_bytes(b[at..at + 2].try_into().unwrap())
}
fn u32_at(b: &[u8], at: usize) -> u32 {
    u32::from_le_bytes(b[at..at + 4].try_into().unwrap())
}
fn u64_at(b: &[u8], at: usize) -> u64 {
    u64::from_le_bytes(b[at..at + 8].try_into().unwrap())
}

fn prot_of(flags: u32) -> i32 {
    (if flags & PF_R != 0 { libc::PROT_READ } else { 0 })
        | (if flags & PF_W != 0 { libc::PROT_WRITE } else { 0 })
        | (if flags & PF_X != 0 { libc::PROT_EXEC } else { 0 })
}

fn fail(what: &str, why: impl std::fmt::Display) -> io::Error {
    eprintln!("SQLAUNCH {what}: {why}");
    io::Error::from_raw_os_error(libc::ENOEXEC)
}

/// Maps the ELF open as [file] as the kernel does an executable's or an
/// interpreter's.
fn map_elf(file: &File, what: &str, page: usize) -> io::Result<Image> {
    let down = |x: usize| x & !(page - 1);
    let up = |x: usize| down(x + page - 1);

    let mut eh = [0u8; 64];
    let elf = file.read_exact_at(&mut eh, 0).is_ok()
        && &eh[..4] == b"\x7fELF"
        && eh[4] == 2 // ELFCLASS64
        && u16_at(&eh, 54) as usize == PHDR_SIZE;
    if !elf {
        return Err(fail(what, "not a 64-bit ELF"));
    }
    let e_type = u16_at(&eh, 16);
    let e_entry = u64_at(&eh, 24) as usize;
    let e_phoff = u64_at(&eh, 32);
    let e_phnum = u16_at(&eh, 56) as usize;

    let mut raw = vec![0u8; e_phnum * PHDR_SIZE];
    file.read_exact_at(&mut raw, e_phoff)
        .map_err(|_| fail(what, "no program headers"))?;
    let ph: Vec<Phdr> = raw
        .chunks_exact(PHDR_SIZE)
        .map(|p| Phdr {
            kind: u32_at(p, 0),
            flags: u32_at(p, 4),
            offset: u64_at(p, 8),
            vaddr: u64_at(p, 16),
            filesz: u64_at(p, 32),
            memsz: u64_at(p, 40),
        })
        .collect();

    let (mut lo, mut hi) = (usize::MAX, 0usize);
    for p in ph.iter().filter(|p| p.kind == PT_LOAD) {
        lo = lo.min(down(p.vaddr as usize));
        hi = hi.max(up((p.vaddr + p.memsz) as usize));
    }
    if lo >= hi {
        return Err(io::Error::from_raw_os_error(libc::ENOEXEC));
    }

    /* The whole span reserved first, so the segments land together. */
    let exec = e_type == ET_EXEC;
    // SAFETY: an anonymous reservation; MAP_FIXED only for a fixed-address
    // executable, whose addresses are its own.
    let span = unsafe {
        libc::mmap(
            if exec { lo as *mut _ } else { std::ptr::null_mut() },
            hi - lo,
            libc::PROT_NONE,
            libc::MAP_PRIVATE | libc::MAP_ANONYMOUS | if exec { libc::MAP_FIXED } else { 0 },
            -1,
            0,
        )
    };
    if span == libc::MAP_FAILED {
        return Err(fail(
            what,
            format_args!("no room: {}", io::Error::last_os_error()),
        ));
    }
    let bias = if exec { 0 } else { span as usize - lo };

    let mut phdr = 0usize;
    for (i, p) in ph.iter().enumerate() {
        if p.kind == PT_PHDR {
            phdr = bias + p.vaddr as usize;
        }
        if p.kind != PT_LOAD {
            continue;
        }
        if phdr == 0 && p.offset == 0 {
            phdr = bias + p.vaddr as usize + e_phoff as usize;
        }

        let start = bias + p.vaddr as usize;
        let file_end = start + p.filesz as usize;
        let mem_end = start + p.memsz as usize;
        let prot = prot_of(p.flags);
        let zeroing = p.memsz > p.filesz && file_end & (page - 1) != 0;

        if p.filesz != 0 {
            // SAFETY: inside the span reserved above.
            let at = unsafe {
                libc::mmap(
                    down(start) as *mut _,
                    up(file_end) - down(start),
                    prot | if zeroing { libc::PROT_WRITE } else { 0 },
                    libc::MAP_PRIVATE | libc::MAP_FIXED,
                    file.as_raw_fd(),
                    down(p.offset as usize) as libc::off_t,
                )
            };
            if at == libc::MAP_FAILED {
                return Err(fail(
                    what,
                    format_args!("segment {i} not mapped: {}", io::Error::last_os_error()),
                ));
            }
        }
        /* The rest of the last page of file data, and the zeroed memory after it. */
        if zeroing {
            // SAFETY: the tail of a page just mapped writable.
            unsafe {
                std::ptr::write_bytes(file_end as *mut u8, 0, up(file_end) - file_end);
                if prot & libc::PROT_WRITE == 0 {
                    libc::mprotect(down(file_end) as *mut _, page, prot);
                }
            }
        }
        if up(mem_end) > up(file_end) {
            // SAFETY: inside the span reserved above.
            let at = unsafe {
                libc::mmap(
                    up(file_end) as *mut _,
                    up(mem_end) - up(file_end),
                    prot,
                    libc::MAP_PRIVATE | libc::MAP_FIXED | libc::MAP_ANONYMOUS,
                    -1,
                    0,
                )
            };
            if at == libc::MAP_FAILED {
                return Err(fail(
                    what,
                    format_args!("bss not mapped: {}", io::Error::last_os_error()),
                ));
            }
        }
    }
    Ok(Image {
        bias,
        entry: bias + e_entry,
        phdr,
        phnum: e_phnum,
    })
}

/// The stack being built for the new program, filled from the top.
struct Stack {
    top: usize,
}

impl Stack {
    /// Copies [s] with its NUL to the top, returning where it went.
    fn push(&mut self, s: &[u8]) -> u64 {
        self.top -= s.len() + 1;
        // SAFETY: inside the stack mapping, far from its bottom.
        unsafe {
            std::ptr::copy_nonoverlapping(s.as_ptr(), self.top as *mut u8, s.len());
            *((self.top + s.len()) as *mut u8) = 0;
        }
        self.top as u64
    }
}

fn auxv(key: u64) -> u64 {
    // SAFETY: getauxval only reads.
    unsafe { libc::getauxval(key as libc::c_ulong) as u64 }
}

/// Enters [loader] for the program in [mem] as the kernel would. Returns only
/// on failure.
fn run_mapped(mem: &File, loader: &CStr, name: &[u8], args: &[CString], page: usize) {
    let Ok(prog) = map_elf(mem, "soloist", page) else {
        return;
    };
    let interp = match File::open(std::ffi::OsStr::from_bytes(loader.to_bytes())) {
        Ok(f) => match map_elf(&f, "loader", page) {
            Ok(i) => i,
            Err(_) => return,
        },
        Err(e) => {
            eprintln!("SQLAUNCH cannot open {}: {e}", loader.to_string_lossy());
            return;
        }
    };

    const STACK_SIZE: usize = 8 << 20;
    // SAFETY: an anonymous mapping for the new program's stack.
    let stack = unsafe {
        libc::mmap(
            std::ptr::null_mut(),
            STACK_SIZE,
            libc::PROT_READ | libc::PROT_WRITE,
            libc::MAP_PRIVATE | libc::MAP_ANONYMOUS | libc::MAP_STACK,
            -1,
            0,
        )
    };
    if stack == libc::MAP_FAILED {
        return;
    }
    let mut st = Stack {
        top: stack as usize + STACK_SIZE,
    };

    let mut env: Vec<&[u8]> = Vec::new();
    // SAFETY: the process environment, a NULL-terminated array of C strings.
    unsafe {
        let mut e = environ;
        while !(*e).is_null() {
            env.push(CStr::from_ptr(*e).to_bytes());
            e = e.add(1);
        }
    }

    let mut argv: Vec<u64> = vec![st.push(name)];
    argv.extend(args.iter().skip(1).map(|a| st.push(a.to_bytes())));
    let envp: Vec<u64> = env.iter().map(|e| st.push(e)).collect();
    let platform = st.push(b"aarch64");
    let execfn = argv[0];
    st.top -= 16;
    let random = st.top;
    // SAFETY: 16 bytes of the stack, filled by getrandom.
    unsafe {
        if libc::syscall(libc::SYS_getrandom, random as *mut u8, 16usize, 0) != 16 {
            std::ptr::write_bytes(random as *mut u8, 0x5a, 16);
        }
    }

    // SAFETY: plain getters.
    let (uid, euid, gid, egid, clk) = unsafe {
        (
            libc::getuid(),
            libc::geteuid(),
            libc::getgid(),
            libc::getegid(),
            libc::sysconf(libc::_SC_CLK_TCK),
        )
    };
    #[rustfmt::skip]
    let aux: [u64; 40] = [
        AT_PHDR, prog.phdr as u64,
        AT_PHENT, PHDR_SIZE as u64,
        AT_PHNUM, prog.phnum as u64,
        AT_PAGESZ, page as u64,
        AT_BASE, interp.bias as u64,
        AT_FLAGS, 0,
        AT_ENTRY, prog.entry as u64,
        AT_UID, uid as u64,
        AT_EUID, euid as u64,
        AT_GID, gid as u64,
        AT_EGID, egid as u64,
        AT_SECURE, 0,
        AT_RANDOM, random as u64,
        AT_HWCAP, auxv(AT_HWCAP),
        AT_HWCAP2, auxv(AT_HWCAP2),
        AT_CLKTCK, clk as u64,
        AT_PLATFORM, platform,
        AT_EXECFN, execfn,
        AT_SYSINFO_EHDR, auxv(AT_SYSINFO_EHDR),
        AT_MINSIGSTKSZ, auxv(AT_MINSIGSTKSZ),
    ];
    // (AT_NULL, 0) ends it, written below.

    let words = 1 + argv.len() + 1 + envp.len() + 1 + aux.len() + 2;
    let sp = (st.top - words * 8) & !15;
    let mut w: Vec<u64> = Vec::with_capacity(words);
    w.push(argv.len() as u64);
    w.extend(&argv);
    w.push(0);
    w.extend(&envp);
    w.push(0);
    w.extend(&aux);
    w.extend([AT_NULL, 0]);
    // SAFETY: below the strings, inside the stack mapping.
    unsafe { std::ptr::copy_nonoverlapping(w.as_ptr(), sp as *mut u64, w.len()) };

    /* As after an exec: every signal back to its default and none blocked.
     * Android's own handlers (the crash reporter's) are bionic code that the
     * loader's world knows nothing of. */
    // SAFETY: plain signal settings for this process, which is about to
    // become Soloist.
    unsafe {
        for sig in 1..65 {
            if sig == libc::SIGKILL || sig == libc::SIGSTOP {
                continue;
            }
            let mut dfl: libc::sigaction = std::mem::zeroed();
            dfl.sa_sigaction = libc::SIG_DFL;
            libc::sigaction(sig, &dfl, std::ptr::null_mut());
        }
        /* Nor the alternate signal stack Rust's runtime set up for this
         * thread: Soloist's handlers would run on it. */
        let off = libc::stack_t {
            ss_sp: std::ptr::null_mut(),
            ss_flags: libc::SS_DISABLE,
            ss_size: 0,
        };
        libc::sigaltstack(&off, std::ptr::null_mut());
        let mut none: libc::sigset_t = std::mem::zeroed();
        libc::sigemptyset(&mut none);
        libc::sigprocmask(libc::SIG_SETMASK, &none, std::ptr::null_mut());

        /* As at the start of any program: the stack, nothing to run at exit. */
        std::arch::asm!(
            "mov sp, x9",
            "mov x0, xzr",
            "mov x29, xzr",
            "mov x30, xzr",
            "br x10",
            in("x9") sp,
            in("x10") interp.entry,
            options(noreturn),
        );
    }
}

/// Soloist starting a helper by running itself again.
///
/// Its /proc/self/exe is this launcher, since the binary only ever lives in a
/// memfd mapped here, so that exec lands in main() with the helper's own
/// arguments rather than ours. The first run left in the environment what it
/// started with (SQ_BIN, SQ_LOADER, SQ_LIBRARY_PATH): the same line is built
/// again, with the helper's arguments after @BIN.
fn helper_line(argv: &[OsString]) -> Option<Vec<OsString>> {
    let bin = std::env::var_os("SQ_BIN")?;
    let loader = std::env::var_os("SQ_LOADER")?;
    let lib = std::env::var_os("SQ_LIBRARY_PATH");
    if argv.iter().skip(1).any(|a| a == "@BIN") {
        return None; /* a first run after all */
    }

    let shown: Vec<_> = argv.iter().skip(1).map(|a| a.to_string_lossy()).collect();
    eprintln!("SQLAUNCH helper: {}", shown.join(" "));

    /* Not Crashpad: it would send Spotify a minidump of Soloist's memory, the
     * account's tokens possibly among it, whenever Soloist crashes. Soloist
     * carries on without it, as it did while this run could not start. */
    if argv.iter().skip(1).any(|a| a == "--type=crashpad-handler") {
        eprintln!("SQLAUNCH crash reporter not started");
        exit(0);
    }

    let mut line = vec![argv[0].clone(), bin, loader];
    if let Some(lib) = lib {
        line.push("--library-path".into());
        line.push(lib);
    }
    line.push("@BIN".into());
    line.extend(argv.iter().skip(1).cloned());
    Some(line)
}

fn cstring(s: &std::ffi::OsStr) -> CString {
    CString::new(s.as_bytes()).unwrap_or_default()
}

fn main() {
    let mut argv: Vec<OsString> = std::env::args_os().collect();
    if let Some(line) = helper_line(&argv) {
        argv = line;
    }
    if argv.len() < 3 {
        let me = argv
            .first()
            .map(|a| a.to_string_lossy().into_owned())
            .unwrap_or_default();
        eprintln!("usage: {me} <binary> <loader> [--library-path <dir>] @BIN [args...]");
        exit(2);
    }
    let page = match auxv(AT_PAGESZ) as usize {
        0 => 4096,
        p => p,
    };

    let mut src = match File::open(&argv[1]) {
        Ok(f) => f,
        Err(e) => {
            eprintln!("SQLAUNCH cannot open {}: {e}", argv[1].to_string_lossy());
            exit(1);
        }
    };
    /* Not close-on-exec: the old way's loader opens it by its /proc path. */
    // SAFETY: memfd_create (API 30 in bionic, so by number) with a C string.
    let mem = unsafe { libc::syscall(libc::SYS_memfd_create, c"soloist".as_ptr(), 0) } as RawFd;
    if mem < 0 {
        eprintln!("SQLAUNCH memfd_create: {}", io::Error::last_os_error());
        exit(1);
    }
    // SAFETY: a descriptor just made and owned here.
    let mut mem = File::from(unsafe { OwnedFd::from_raw_fd(mem) });
    if let Err(e) = io::copy(&mut src, &mut mem) {
        eprintln!("SQLAUNCH copy: {e}");
        exit(1);
    }
    drop(src);

    /* The SQ_ names stay as well: libsqguard takes the LD_ ones out again once
     * glibc has read them, so that a program Soloist starts (itself again,
     * through this launcher, above all) does not have Android's linker load
     * glibc's libraries; a helper of its own gets them back from here. */
    // SAFETY (set_var): single-threaded, before anything else runs.
    unsafe {
        for name in ["LD_PRELOAD", "LD_AUDIT"] {
            if let Some(v) = std::env::var_os(format!("SQ_{name}")) {
                std::env::set_var(name, v);
            }
        }
        std::env::set_var("SQ_BIN", &argv[1]);
        std::env::set_var("SQ_LOADER", &argv[2]);
    }

    /* The program's own arguments: what follows @BIN; the library path, as
     * the loader would take it run by hand, goes in the environment. */
    let mut bin = None;
    let mut i = 3;
    while i < argv.len() {
        if argv[i] == "--library-path" && i + 1 < argv.len() {
            // SAFETY: as above.
            unsafe {
                std::env::set_var("LD_LIBRARY_PATH", &argv[i + 1]);
                std::env::set_var("SQ_LIBRARY_PATH", &argv[i + 1]);
            }
        }
        if argv[i] == "@BIN" {
            bin = Some(i);
            break;
        }
        i += 1;
    }
    let loader = cstring(&argv[2]);
    if let Some(bin) = bin {
        let args: Vec<CString> = argv[bin..].iter().map(|a| cstring(a)).collect();
        run_mapped(&mem, &loader, argv[1].as_bytes(), &args, page);
        eprintln!("SQLAUNCH mapping refused, trying the loader on the memfd");
    }

    let path = format!("/proc/self/fd/{}", mem.as_raw_fd());
    let line: Vec<CString> = argv[2..]
        .iter()
        .map(|a| {
            if a == "@BIN" {
                CString::new(path.clone()).unwrap()
            } else {
                cstring(a)
            }
        })
        .collect();
    let mut ptrs: Vec<*const c_char> = line.iter().map(|a| a.as_ptr()).collect();
    ptrs.push(std::ptr::null());
    // SAFETY: SIGPIPE back to its default (Rust's runtime ignores it, and an
    // ignored signal stays ignored across exec), then execv with a
    // NULL-terminated array of C strings that outlive it.
    unsafe {
        libc::signal(libc::SIGPIPE, libc::SIG_DFL);
        libc::execv(loader.as_ptr(), ptrs.as_ptr());
    }
    eprintln!(
        "SQLAUNCH exec {}: {}",
        loader.to_string_lossy(),
        io::Error::last_os_error()
    );
    exit(1);
}
