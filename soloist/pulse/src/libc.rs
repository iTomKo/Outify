//! The glibc declarations this library uses, sized for glibc's aarch64 ABI.
//! Declared here rather than taken from the libc crate, which would put
//! -lc -lm -lrt -lpthread on the link line, found on the build machine.
#![allow(non_camel_case_types)]

use core::ffi::{c_char, c_int, c_long, c_void};

pub type pthread_t = u64;

/// glibc's pthread_mutex_t and pthread_cond_t are 48 bytes on aarch64; room
/// for 64, as the C did. All zero is the static initialiser of both.
#[repr(C, align(8))]
pub struct pthread_mutex_t([u8; 64]);
#[repr(C, align(8))]
pub struct pthread_cond_t([u8; 64]);
#[repr(C, align(8))]
pub struct pthread_mutexattr_t(pub [u8; 16]);

pub const PTHREAD_MUTEX_INITIALIZER: pthread_mutex_t = pthread_mutex_t([0; 64]);
pub const PTHREAD_COND_INITIALIZER: pthread_cond_t = pthread_cond_t([0; 64]);
pub const PTHREAD_MUTEX_RECURSIVE: c_int = 1;

#[repr(C)]
pub struct timespec {
    pub tv_sec: c_long,
    pub tv_nsec: c_long,
}

pub const CLOCK_REALTIME: c_int = 0;
pub const CLOCK_MONOTONIC: c_int = 1;
pub const O_RDONLY: c_int = 0;
pub const O_WRONLY: c_int = 0o1;
pub const O_CREAT: c_int = 0o100;
pub const O_TRUNC: c_int = 0o1000;
pub const F_OK: c_int = 0;

unsafe extern "C" {
    pub fn malloc(n: usize) -> *mut c_void;
    pub fn calloc(n: usize, size: usize) -> *mut c_void;
    pub fn realloc(p: *mut c_void, n: usize) -> *mut c_void;
    pub fn aligned_alloc(align: usize, n: usize) -> *mut c_void;
    pub fn free(p: *mut c_void);
    pub fn abort() -> !;
    pub fn getenv(name: *const c_char) -> *mut c_char;
    pub fn access(path: *const c_char, mode: c_int) -> c_int;
    pub fn open(path: *const c_char, flags: c_int, ...) -> c_int;
    pub fn read(fd: c_int, buf: *mut c_void, n: usize) -> isize;
    pub fn write(fd: c_int, buf: *const c_void, n: usize) -> isize;
    pub fn close(fd: c_int) -> c_int;
    pub fn dprintf(fd: c_int, fmt: *const c_char, ...) -> c_int;
    pub fn gettimeofday(tv: *mut c_void, tz: *mut c_void) -> c_int;
    pub fn clock_gettime(clock: c_int, t: *mut timespec) -> c_int;
    pub fn nanosleep(t: *const timespec, rem: *mut timespec) -> c_int;
    pub fn pthread_create(
        t: *mut pthread_t,
        attr: *const c_void,
        f: extern "C" fn(*mut c_void) -> *mut c_void,
        arg: *mut c_void,
    ) -> c_int;
    pub fn pthread_join(t: pthread_t, ret: *mut *mut c_void) -> c_int;
    pub fn pthread_mutexattr_init(a: *mut pthread_mutexattr_t) -> c_int;
    pub fn pthread_mutexattr_settype(a: *mut pthread_mutexattr_t, kind: c_int) -> c_int;
    pub fn pthread_mutexattr_destroy(a: *mut pthread_mutexattr_t) -> c_int;
    pub fn pthread_mutex_init(m: *mut pthread_mutex_t, a: *const pthread_mutexattr_t) -> c_int;
    pub fn pthread_mutex_lock(m: *mut pthread_mutex_t) -> c_int;
    pub fn pthread_mutex_unlock(m: *mut pthread_mutex_t) -> c_int;
    pub fn pthread_cond_init(c: *mut pthread_cond_t, a: *const c_void) -> c_int;
    pub fn pthread_cond_broadcast(c: *mut pthread_cond_t) -> c_int;
    pub fn pthread_cond_timedwait(
        c: *mut pthread_cond_t,
        m: *mut pthread_mutex_t,
        t: *const timespec,
    ) -> c_int;
}
