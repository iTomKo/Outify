//! The little of glibc this library needs, wrapped: memory, locks, time,
//! the environment and small files.

use core::alloc::{GlobalAlloc, Layout};
use core::cell::UnsafeCell;
use core::ffi::{CStr, c_int, c_void};

// ------------------------------------------------------------- runtime glue

use crate::libc;
pub use crate::libc::dprintf;

struct Malloc;

// SAFETY: glibc's allocator, which honours any alignment through aligned_alloc.
unsafe impl GlobalAlloc for Malloc {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        // SAFETY: as GlobalAlloc requires.
        unsafe {
            if l.align() <= 16 {
                libc::malloc(l.size()).cast()
            } else {
                libc::aligned_alloc(l.align(), l.size().next_multiple_of(l.align())).cast()
            }
        }
    }
    unsafe fn alloc_zeroed(&self, l: Layout) -> *mut u8 {
        if l.align() <= 16 {
            // SAFETY: as GlobalAlloc requires.
            unsafe { libc::calloc(1, l.size()).cast() }
        } else {
            // SAFETY: as GlobalAlloc requires.
            let p = unsafe { self.alloc(l) };
            if !p.is_null() {
                // SAFETY: [l.size()] bytes just allocated.
                unsafe { p.write_bytes(0, l.size()) };
            }
            p
        }
    }
    unsafe fn dealloc(&self, p: *mut u8, _l: Layout) {
        // SAFETY: memory from malloc or aligned_alloc.
        unsafe { libc::free(p.cast()) }
    }
    unsafe fn realloc(&self, p: *mut u8, l: Layout, size: usize) -> *mut u8 {
        if l.align() <= 16 {
            // SAFETY: memory from malloc.
            return unsafe { libc::realloc(p.cast(), size).cast() };
        }
        // SAFETY: a fresh block, the old one copied and freed.
        unsafe {
            let new = self.alloc(Layout::from_size_align_unchecked(size, l.align()));
            if !new.is_null() {
                core::ptr::copy_nonoverlapping(p, new, l.size().min(size));
                libc::free(p.cast());
            }
            new
        }
    }
}

#[global_allocator]
static ALLOC: Malloc = Malloc;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    // SAFETY: libc's abort; there is nothing to unwind to inside Soloist.
    unsafe { libc::abort() }
}

// ------------------------------------------------------------------ globals

/// A global touched under the mainloop's lock (or once), as C's were.
pub struct Global<T>(UnsafeCell<T>);
// SAFETY: every use states which lock guards it.
unsafe impl<T> Sync for Global<T> {}
impl<T> Global<T> {
    pub const fn new(v: T) -> Self {
        Self(UnsafeCell::new(v))
    }
    pub fn get(&self) -> *mut T {
        self.0.get()
    }
}

// -------------------------------------------------------------------- locks

/// A pthread mutex kept in place, locked and unlocked across calls into this
/// library as PulseAudio's mainloop lock is (so not a Rust guard).
pub struct Lock(UnsafeCell<libc::pthread_mutex_t>);
// SAFETY: a pthread mutex is made to be shared between threads.
unsafe impl Sync for Lock {}

impl Lock {
    pub const fn new_static() -> Self {
        Self(UnsafeCell::new(libc::PTHREAD_MUTEX_INITIALIZER))
    }
    pub const fn new_recursive() -> Self {
        Self::new_static()
    }
    /// Makes it recursive, in place: Soloist takes the mainloop's lock and
    /// calls in, and callbacks run with it held call in again.
    pub fn init_recursive(&self) {
        // SAFETY: an unused mutex, at its final address.
        unsafe {
            let mut a = libc::pthread_mutexattr_t([0; 16]);
            libc::pthread_mutexattr_init(&mut a);
            libc::pthread_mutexattr_settype(&mut a, libc::PTHREAD_MUTEX_RECURSIVE);
            libc::pthread_mutex_init(self.0.get(), &a);
            libc::pthread_mutexattr_destroy(&mut a);
        }
    }
    pub fn lock(&self) {
        // SAFETY: an initialised mutex.
        unsafe { libc::pthread_mutex_lock(self.0.get()) };
    }
    /// 0, or an error where this thread does not hold it.
    pub fn unlock(&self) -> c_int {
        // SAFETY: an initialised mutex.
        unsafe { libc::pthread_mutex_unlock(self.0.get()) }
    }
}

pub struct Cond(UnsafeCell<libc::pthread_cond_t>);
// SAFETY: as Lock.
unsafe impl Sync for Cond {}

impl Cond {
    pub const fn new() -> Self {
        Self(UnsafeCell::new(libc::PTHREAD_COND_INITIALIZER))
    }
    pub fn init(&self) {
        // SAFETY: an unused condition, at its final address.
        unsafe { libc::pthread_cond_init(self.0.get(), core::ptr::null()) };
    }
    pub fn broadcast(&self) {
        // SAFETY: an initialised condition.
        unsafe { libc::pthread_cond_broadcast(self.0.get()) };
    }
    /// Waits at most [ms] for a broadcast, [lock] held by the caller.
    pub fn wait_ms(&self, lock: &Lock, ms: i64) {
        // SAFETY: an initialised condition and a mutex the caller holds.
        unsafe {
            let mut t = libc::timespec {
                tv_sec: 0,
                tv_nsec: 0,
            };
            libc::clock_gettime(libc::CLOCK_REALTIME, &mut t);
            t.tv_nsec += ms * 1_000_000;
            if t.tv_nsec >= 1_000_000_000 {
                t.tv_sec += 1;
                t.tv_nsec -= 1_000_000_000;
            }
            libc::pthread_cond_timedwait(self.0.get(), lock.0.get(), &t);
        }
    }
}

// --------------------------------------------------------------------- time

pub fn now_us() -> u64 {
    // SAFETY: clock_gettime into a local.
    unsafe {
        let mut t = libc::timespec {
            tv_sec: 0,
            tv_nsec: 0,
        };
        libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t);
        t.tv_sec as u64 * 1_000_000 + t.tv_nsec as u64 / 1000
    }
}

pub fn sleep_us(us: u64) {
    let t = libc::timespec {
        tv_sec: (us / 1_000_000) as _,
        tv_nsec: ((us % 1_000_000) * 1000) as _,
    };
    // SAFETY: nanosleep with a local.
    unsafe { libc::nanosleep(&t, core::ptr::null_mut()) };
}

// ------------------------------------------------------- environment, files

pub fn env(name: &CStr) -> Option<&'static CStr> {
    // SAFETY: getenv; nothing here changes the environment.
    unsafe {
        let v = libc::getenv(name.as_ptr());
        if v.is_null() {
            None
        } else {
            Some(CStr::from_ptr(v))
        }
    }
}

/// Up to N - 1 bytes of a small file.
pub struct Small<const N: usize> {
    buf: [u8; N],
    len: usize,
}
impl<const N: usize> Small<N> {
    pub fn as_slice(&self) -> &[u8] {
        &self.buf[..self.len]
    }
}

pub fn read_small<const N: usize>(path: &CStr) -> Option<Small<N>> {
    let mut s = Small { buf: [0; N], len: 0 };
    // SAFETY: open, read into a local buffer, close.
    unsafe {
        let fd = libc::open(path.as_ptr(), libc::O_RDONLY);
        if fd < 0 {
            return None;
        }
        let n = libc::read(fd, s.buf.as_mut_ptr().cast::<c_void>(), N - 1);
        libc::close(fd);
        if n <= 0 {
            return None;
        }
        s.len = n as usize;
    }
    Some(s)
}

/// strtol(text, &end, 10): the number at the start of [text] after any white
/// space, 0 if there is none, and how many bytes it took (0 then).
pub fn strtol(text: &[u8]) -> (i64, usize) {
    let mut i = 0;
    while i < text.len() && matches!(text[i], b' ' | b'\t' | b'\n' | 0x0b | 0x0c | b'\r') {
        i += 1;
    }
    let negative = i < text.len() && text[i] == b'-';
    if i < text.len() && (text[i] == b'-' || text[i] == b'+') {
        i += 1;
    }
    let start = i;
    let mut v: i64 = 0;
    while i < text.len() && text[i].is_ascii_digit() {
        v = v.saturating_mul(10).saturating_add((text[i] - b'0') as i64);
        i += 1;
    }
    if i == start {
        return (0, 0);
    }
    (if negative { -v } else { v }, i)
}
