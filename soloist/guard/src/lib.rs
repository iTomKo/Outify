//! LD_PRELOAD for Soloist on Android, loaded by glibc's loader.
//!
//! - keeps libsqaudit's SIGSYS handler in place and SIGSYS unblocked;
//!   everything else about signals is Soloist's own;
//! - takes glibc's loader variables out of the environment once read.
//!
//! No std: it links only against the patched glibc's libc.so.6.
#![no_std]

use core::ffi::{CStr, c_char, c_int, c_void};
use core::sync::atomic::{AtomicPtr, Ordering};

const RTLD_NEXT: *mut c_void = -1isize as *mut c_void;
const SIGSYS: c_int = 31;
const SIG_BLOCK: c_int = 0;
const SIG_SETMASK: c_int = 2;

unsafe extern "C" {
    fn dlsym(handle: *mut c_void, name: *const c_char) -> *mut c_void;
    fn dprintf(fd: c_int, fmt: *const c_char, ...) -> c_int;
    fn unsetenv(name: *const c_char) -> c_int;
    fn abort() -> !;
}

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    // SAFETY: libc's abort.
    unsafe { abort() }
}

/// The next definition of [name] after this library, looked up once.
fn next(cache: &AtomicPtr<c_void>, name: &CStr) -> *mut c_void {
    let mut f = cache.load(Ordering::Acquire);
    if f.is_null() {
        // SAFETY: dlsym with a valid name.
        f = unsafe { dlsym(RTLD_NEXT, name.as_ptr()) };
        cache.store(f, Ordering::Release);
    }
    f
}

/* glibc's loader has read these by now and keeps what it took from them.
 * Left in the environment, they would reach whatever Soloist starts: Soloist
 * running itself again starts the launcher (its /proc/self/exe), and
 * Android's linker would then load glibc's libraries for it and fail
 * ("cannot find verneed/verdef ... _res"). The launcher puts them back for a
 * helper from their SQ_ copies. */
extern "C" fn forget_loader_environment() {
    // SAFETY: unsetenv with valid names, before Soloist's own code runs.
    unsafe {
        unsetenv(c"LD_PRELOAD".as_ptr());
        unsetenv(c"LD_AUDIT".as_ptr());
        unsetenv(c"LD_LIBRARY_PATH".as_ptr());
    }
}

#[used]
#[unsafe(link_section = ".init_array")]
static INIT: extern "C" fn() = forget_loader_environment;

type SigactionFn = unsafe extern "C" fn(c_int, *const c_void, *mut c_void) -> c_int;
type SignalFn = unsafe extern "C" fn(c_int, *mut c_void) -> *mut c_void;
type MaskFn = unsafe extern "C" fn(c_int, *const SigSet, *mut c_void) -> c_int;

static REAL_SIGACTION: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());
static REAL_SIGNAL: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());
static REAL_SIGPROCMASK: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());
static REAL_PTHREAD_SIGMASK: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());

/// # Safety
/// As libc's sigaction.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sigaction(sig: c_int, act: *const c_void, old: *mut c_void) -> c_int {
    // SAFETY: glibc's own sigaction, which this one stands in front of.
    unsafe {
        let real: SigactionFn = core::mem::transmute(next(&REAL_SIGACTION, c"sigaction"));
        if sig == SIGSYS && !act.is_null() {
            dprintf(2, c"SQSECCOMP kept the SIGSYS handler\n".as_ptr());
            return real(sig, core::ptr::null(), old);
        }
        real(sig, act, old)
    }
}

/// # Safety
/// As libc's signal.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn signal(sig: c_int, handler: *mut c_void) -> *mut c_void {
    if sig == SIGSYS {
        return core::ptr::null_mut();
    }
    // SAFETY: glibc's own signal.
    unsafe {
        let real: SignalFn = core::mem::transmute(next(&REAL_SIGNAL, c"signal"));
        real(sig, handler)
    }
}

/* A thread with SIGSYS blocked is killed by the kernel when the filter
 * refuses one of its calls, handler or not; so SIGSYS is never blocked. */
#[repr(C)]
#[derive(Clone, Copy)]
pub struct SigSet([u64; 16]);

/// [set] with SIGSYS taken out, for a call that blocks or sets the mask.
///
/// # Safety
/// [set] is null or points to a sigset_t.
unsafe fn unblock_sys(how: c_int, set: *const SigSet, copy: &mut SigSet) -> *const SigSet {
    if set.is_null() || (how != SIG_SETMASK && how != SIG_BLOCK) {
        return set;
    }
    // SAFETY: checked non-null above; glibc's sigset_t is 128 bytes.
    *copy = unsafe { *set };
    copy.0[0] &= !(1u64 << (SIGSYS - 1));
    copy
}

/// # Safety
/// As libc's sigprocmask.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sigprocmask(how: c_int, set: *const SigSet, old: *mut c_void) -> c_int {
    let mut copy = SigSet([0; 16]);
    // SAFETY: glibc's own sigprocmask, with the set checked as above.
    unsafe {
        let real: MaskFn = core::mem::transmute(next(&REAL_SIGPROCMASK, c"sigprocmask"));
        real(how, unblock_sys(how, set, &mut copy), old)
    }
}

/// # Safety
/// As libc's pthread_sigmask.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pthread_sigmask(how: c_int, set: *const SigSet, old: *mut c_void) -> c_int {
    let mut copy = SigSet([0; 16]);
    // SAFETY: glibc's own pthread_sigmask, with the set checked as above.
    unsafe {
        let real: MaskFn = core::mem::transmute(next(&REAL_PTHREAD_SIGMASK, c"pthread_sigmask"));
        real(how, unblock_sys(how, set, &mut copy), old)
    }
}
