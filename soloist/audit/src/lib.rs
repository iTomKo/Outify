//! LD_AUDIT module for Soloist on Android: catches the SIGSYS the app
//! sandbox's seccomp filter raises for a system call it does not allow, says
//! which one, and makes the call return -ENOSYS so glibc takes its fallback.
//! The call is never executed: the kernel has already refused it.
//!
//! Raw system calls only and no libc at all, since it runs before libc is set
//! up. Built for aarch64-unknown-linux-gnu.
#![no_std]

use core::arch::{asm, naked_asm};
use core::cell::UnsafeCell;
use core::ffi::c_void;

const SYS_WRITE: usize = 64;
const SYS_RT_SIGACTION: usize = 134;
const SIGSYS: usize = 31;
const SA_SIGINFO: u64 = 0x4;
const SA_RESTORER: u64 = 0x0400_0000;
const ENOSYS: i64 = 38;

/// Where the kernel's siginfo keeps the number of a refused call
/// (`si_syscall`), and the ucontext the saved x0 (`uc_mcontext.regs[0]`).
const SI_SYSCALL: usize = 24;
const UC_X0: usize = 184;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    // SAFETY: a breakpoint; there is nothing else to unwind to.
    unsafe { asm!("brk #1", options(noreturn)) }
}

unsafe fn sys(n: usize, a: usize, b: usize, c: usize, d: usize) -> isize {
    let ret: isize;
    // SAFETY: a plain system call; the caller passes valid arguments.
    unsafe {
        asm!("svc 0", in("x8") n, inlateout("x0") a as isize => ret,
             in("x1") b, in("x2") c, in("x3") d, options(nostack));
    }
    ret
}

fn put(s: &[u8]) {
    // SAFETY: write(2) of a buffer we own.
    unsafe { sys(SYS_WRITE, 2, s.as_ptr() as usize, s.len(), 0) };
}

/// The calls already reported, so each is said once.
struct Seen(UnsafeCell<[u8; 512]>);
// SAFETY: a byte per call number, set to 1 at most; a race only says a line twice.
unsafe impl Sync for Seen {}
static SEEN: Seen = Seen(UnsafeCell::new([0; 512]));

unsafe extern "C" fn handler(_sig: i32, info: *mut c_void, uc: *mut c_void) {
    // SAFETY: the kernel hands a siginfo and a ucontext laid out for aarch64.
    unsafe {
        let nr = *(info.cast::<u8>().add(SI_SYSCALL).cast::<i32>());
        if (0..512).contains(&nr) {
            let seen = &mut *SEEN.0.get();
            if seen[nr as usize] == 0 {
                seen[nr as usize] = 1;
                report(nr as u32);
            }
        }
        *(uc.cast::<u8>().add(UC_X0).cast::<i64>()) = -ENOSYS;
    }
}

#[inline(never)]
fn report(nr: u32) {
    const HEAD: &[u8] = b"SQSECCOMP syscall=";
    let mut line = [0u8; 32];
    let mut i = 0;
    while i < HEAD.len() {
        line[i] = HEAD[i];
        i += 1;
    }
    let mut digits = [0u8; 10];
    let (mut k, mut v) = (0, nr);
    loop {
        digits[k] = b'0' + (v % 10) as u8;
        k += 1;
        v /= 10;
        if v == 0 {
            break;
        }
    }
    while k > 0 {
        k -= 1;
        line[i] = digits[k];
        i += 1;
    }
    line[i] = b'\n';
    put(&line[..=i]);
}

/// Returns from the handler: rt_sigreturn.
#[unsafe(naked)]
unsafe extern "C" fn restorer() {
    naked_asm!("mov x8, #139", "svc 0");
}

/// The kernel's struct sigaction for aarch64.
#[repr(C)]
struct KSigaction {
    handler: usize,
    flags: u64,
    restorer: usize,
    mask: u64,
}

/// The first call glibc's loader makes into an audit module: the handler is
/// put in place here, before any other code of the process runs.
#[unsafe(no_mangle)]
pub extern "C" fn la_version(version: u32) -> u32 {
    let sa = KSigaction {
        handler: handler as *const () as usize,
        flags: SA_SIGINFO | SA_RESTORER,
        restorer: restorer as *const () as usize,
        mask: 0,
    };
    // SAFETY: rt_sigaction with a valid struct and the kernel's sigset size.
    unsafe { sys(SYS_RT_SIGACTION, SIGSYS, &sa as *const KSigaction as usize, 0, 8) };
    put(b"SQSECCOMP armed\n");
    version
}
