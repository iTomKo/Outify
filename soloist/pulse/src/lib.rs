//! A minimal libpulse.so.0 for Spotify Soloist on Android.
//!
//! Soloist dlopens libpulse and plays through the threaded-mainloop and
//! stream API. There is no PulseAudio on Android, and no daemon is wanted:
//! this library implements just the calls Soloist makes, keeps what it writes
//! in a ring buffer, and a drain thread hands the PCM on at the pace it would
//! play.
//!
//! Where the PCM goes:
//!   SQUARE_PCM_FD=<n>    an inherited descriptor (a pipe the app reads), which
//!                        then paces the drain by blocking;
//!   SQUARE_PCM_PATH=<p>  a file, paced by the clock (for the probe);
//!   SQUARE_PCM_FIFO=<p>  a FIFO the app reads, in packets (see [send]);
//!                        paced by the reader;
//!   neither              dropped, paced by the clock.
//! Each stream is announced by a line "SQPCM <format> <rate> <channels>" on
//! stderr.
//!
//! Built for aarch64-unknown-linux-gnu without std, against the patched glibc.
//! The objects handed to Soloist are its pointers to keep: everything here
//! follows PulseAudio's rules (callbacks on the mainloop thread with its lock
//! held, the lock taken by the caller around each call), not Rust's.
#![no_std]
#![allow(clippy::missing_safety_doc, non_camel_case_types)]

extern crate alloc;

mod libc;
mod sys;

use alloc::boxed::Box;
use alloc::collections::VecDeque;
use alloc::vec;
use alloc::vec::Vec;
use core::ffi::{c_char, c_int, c_uint, c_void};
use core::ptr::{self, null_mut};
use core::sync::atomic::{AtomicBool, Ordering};

use sys::{Global, Lock, env, now_us, read_small, sleep_us};

// ------------------------------------------------------------------ to the app

/* One FIFO for the life of the process, shared by every stream Soloist opens:
 * the app reads it from start to end. Each packet is "SQPC", a type, three
 * bytes of padding and a little-endian length, then the payload:
 *   'H' format: u32 rate, u32 channels, u32 encoding (a stream begins)
 *   'A' audio:  interleaved PCM in that encoding: 1 signed 16-bit,
 *               2 32-bit float (Soloist's own, lossless FLAC kept whole)
 *   'P' pause   'R' resume   'F' flush   (no payload)
 *   'V' volume:  u32, PA_VOLUME_NORM (0x10000) = full; applied by the app
 *   'N' the new song is heard: the first of it after a song was kept to
 *       dissolve, so the player can show it then and not at the skip
 *   'L' u32 ms of music given by Soloist and not yet heard */
struct Fifo {
    fd: c_int, // -2 until opened
}
static FIFO: Global<Fifo> = Global::new(Fifo { fd: -2 });
static FIFO_LOCK: Lock = Lock::new_static();

fn fifo() -> c_int {
    // Under FIFO_LOCK, so two streams starting together cannot both open it.
    // The open blocks until the app reads; writers wait on the lock meanwhile.
    FIFO_LOCK.lock();
    // SAFETY: only touched with FIFO_LOCK held.
    let fd = unsafe {
        let f = FIFO.get();
        if (*f).fd == -2 {
            (*f).fd = match env(c"SQUARE_PCM_FIFO") {
                Some(p) if !p.to_bytes().is_empty() => libc::open(p.as_ptr(), libc::O_WRONLY),
                _ => -1,
            };
        }
        (*f).fd
    };
    FIFO_LOCK.unlock();
    fd
}

fn write_all(fd: c_int, mut data: &[u8]) -> bool {
    while !data.is_empty() {
        // SAFETY: write(2) of a slice.
        let w = unsafe { libc::write(fd, data.as_ptr().cast(), data.len()) };
        if w <= 0 {
            return false;
        }
        data = &data[w as usize..];
    }
    true
}

fn send(kind: u8, data: &[u8]) {
    let fd = fifo();
    if fd < 0 {
        return;
    }
    let n = (data.len() as u32).to_le_bytes();
    let head = [b'S', b'Q', b'P', b'C', kind, 0, 0, 0, n[0], n[1], n[2], n[3]];
    FIFO_LOCK.lock();
    if write_all(fd, &head) {
        write_all(fd, data);
    }
    FIFO_LOCK.unlock();
}

fn send_u32(kind: u8, v: u32) {
    send(kind, &v.to_le_bytes());
}

/* The song being left, kept to dissolve into the next one. Not the stream's:
 * Soloist closes its stream and opens another for a new context, and the
 * dissolve has to carry across. */
struct Tail {
    data: Option<Vec<u8>>,
    pos: usize,
    since: u64,
    /// It came from a stream that closed: there is no old song left to wait
    /// on, so it plays on its own at once.
    closed: bool,
    /// A tail was kept and the song after it has not been heard yet.
    wait_new: bool,
}
static TAIL: Global<Tail> = Global::new(Tail {
    data: None,
    pos: 0,
    since: 0,
    closed: false,
    wait_new: false,
});

fn tail() -> &'static mut Tail {
    // SAFETY: touched with the mainloop lock held (Soloist's calls, the drain
    // thread), as the C globals were.
    unsafe { &mut *TAIL.get() }
}

fn drop_tail() {
    let t = tail();
    t.data = None;
    t.pos = 0;
}

// ------------------------------------------------------------------ pulse ABI

pub type pa_sample_format_t = c_int;
const PA_SAMPLE_U8: c_int = 0;
const PA_SAMPLE_ALAW: c_int = 1;
const PA_SAMPLE_ULAW: c_int = 2;
const PA_SAMPLE_S16LE: c_int = 3;
const PA_SAMPLE_S16BE: c_int = 4;
const PA_SAMPLE_FLOAT32LE: c_int = 5;
const PA_SAMPLE_S32LE: c_int = 7;
const PA_SAMPLE_S24LE: c_int = 9;
const PA_SAMPLE_S24BE: c_int = 10;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct pa_sample_spec {
    format: pa_sample_format_t,
    rate: u32,
    channels: u8,
}

#[repr(C)]
pub struct pa_channel_map {
    channels: u8,
    map: [c_int; 32],
}

pub type pa_volume_t = u32;
pub type pa_usec_t = u64;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct pa_cvolume {
    channels: u8,
    values: [pa_volume_t; 32],
}

const PA_VOLUME_NORM: u32 = 0x10000;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct timeval {
    tv_sec: i64,
    tv_usec: i64,
}

#[repr(C)]
pub struct pa_timing_info {
    timestamp: timeval,
    synchronized_clocks: c_int,
    sink_usec: pa_usec_t,
    source_usec: pa_usec_t,
    transport_usec: pa_usec_t,
    playing: c_int,
    write_index_corrupt: c_int,
    write_index: i64,
    read_index_corrupt: c_int,
    read_index: i64,
    configured_sink_usec: pa_usec_t,
    configured_source_usec: pa_usec_t,
    since_underrun: u64,
}

#[repr(C)]
pub struct pa_sink_input_info {
    index: u32,
    name: *const c_char,
    owner_module: u32,
    client: u32,
    sink: u32,
    sample_spec: pa_sample_spec,
    channel_map: pa_channel_map,
    volume: pa_cvolume,
    buffer_usec: pa_usec_t,
    sink_usec: pa_usec_t,
    resample_method: *const c_char,
    driver: *const c_char,
    mute: c_int,
    proplist: *mut c_void,
    corked: c_int,
    has_volume: c_int,
    volume_writable: c_int,
    format: *mut c_void,
}

const PA_CONTEXT_UNCONNECTED: c_int = 0;
const PA_CONTEXT_CONNECTING: c_int = 1;
const PA_CONTEXT_READY: c_int = 4;
const PA_CONTEXT_TERMINATED: c_int = 6;
const PA_STREAM_CREATING: c_int = 1;
const PA_STREAM_READY: c_int = 2;
const PA_STREAM_TERMINATED: c_int = 4;
const PA_OPERATION_DONE: c_int = 1;
const PA_STREAM_START_CORKED: c_int = 0x1;

pub type pa_context_notify_cb_t = Option<unsafe extern "C" fn(*mut pa_context, *mut c_void)>;
pub type pa_context_success_cb_t = Option<unsafe extern "C" fn(*mut pa_context, c_int, *mut c_void)>;
pub type pa_context_subscribe_cb_t = Option<unsafe extern "C" fn(*mut pa_context, c_int, u32, *mut c_void)>;
pub type pa_sink_input_info_cb_t =
    Option<unsafe extern "C" fn(*mut pa_context, *const pa_sink_input_info, c_int, *mut c_void)>;
pub type pa_stream_notify_cb_t = Option<unsafe extern "C" fn(*mut pa_stream, *mut c_void)>;
pub type pa_stream_success_cb_t = Option<unsafe extern "C" fn(*mut pa_stream, c_int, *mut c_void)>;
pub type pa_free_cb_t = Option<unsafe extern "C" fn(*mut c_void)>;

// -------------------------------------------------------------------- objects

/// One deferred callback, run on the mainloop thread with the lock held, as
/// PulseAudio runs every callback.
enum Job {
    ContextState(*mut pa_context, c_int),
    ContextSuccess(*mut pa_context, pa_context_success_cb_t, *mut c_void),
    SinkInputInfo(*mut pa_context, pa_sink_input_info_cb_t, *mut c_void),
    StreamState(*mut pa_stream, c_int),
    StreamStarted(*mut pa_stream),
    StreamSuccess(*mut pa_stream, pa_stream_success_cb_t, *mut c_void),
}

impl Job {
    /// The object it is for.
    fn owner(&self) -> *mut c_void {
        match *self {
            Job::ContextState(c, _) | Job::ContextSuccess(c, ..) | Job::SinkInputInfo(c, ..) => c.cast(),
            Job::StreamState(s, _) | Job::StreamStarted(s) | Job::StreamSuccess(s, ..) => s.cast(),
        }
    }

    unsafe fn run(self) {
        // SAFETY: the objects a job names are alive: jobs for one about to go
        // are taken out first (purge).
        unsafe {
            match self {
                Job::ContextState(c, state) => {
                    (*c).state = state;
                    if let Some(cb) = (*c).state_cb {
                        cb(c, (*c).state_ud);
                    }
                }
                Job::ContextSuccess(c, cb, ud) => {
                    if let Some(cb) = cb {
                        cb(c, 1, ud);
                    }
                }
                Job::SinkInputInfo(c, cb, ud) => sink_input_info(c, cb, ud),
                Job::StreamState(s, state) => {
                    (*s).state = state;
                    if let Some(cb) = (*s).state_cb {
                        cb(s, (*s).state_ud);
                    }
                }
                Job::StreamStarted(s) => {
                    if let Some(cb) = (*s).started_cb {
                        cb(s, (*s).started_ud);
                    }
                }
                Job::StreamSuccess(s, cb, ud) => {
                    if let Some(cb) = cb {
                        cb(s, 1, ud);
                    }
                }
            }
        }
    }
}

#[repr(C)]
pub struct pa_mainloop_api {
    userdata: *mut c_void,
}

pub struct pa_threaded_mainloop {
    lock: Lock,
    cond: sys::Cond,
    thread: libc::pthread_t,
    running: bool,
    stopping: bool,
    jobs: VecDeque<Job>,
    api: pa_mainloop_api,
}

pub struct pa_context {
    lp: *mut pa_threaded_mainloop,
    state: c_int,
    state_cb: pa_context_notify_cb_t,
    state_ud: *mut c_void,
    stream: *mut pa_stream,
}

pub struct pa_operation {
    _refs: c_int,
}

pub struct pa_proplist {
    _unused: u64,
}

const RING_MS: i64 = 1500;
/// The longest dissolve the app's settings offer, and a little over.
const XFADE_CAP_MS: i64 = 12000;

pub struct pa_stream {
    ctx: *mut pa_context,
    state: c_int,
    spec: pa_sample_spec,
    frame: usize,
    state_cb: pa_stream_notify_cb_t,
    state_ud: *mut c_void,
    started_cb: pa_stream_notify_cb_t,
    started_ud: *mut c_void,
    underflow_cb: pa_stream_notify_cb_t,
    underflow_ud: *mut c_void,
    corked: bool,
    started: bool,
    volume: pa_cvolume,
    ring: Vec<u8>,
    head: usize,
    used: usize,
    /// What is offered as writable, whatever the ring has grown to.
    target: usize,
    /// Corked by Soloist for a change of song the app asked for: Soloist is
    /// told it is corked, the music keeps going from the ring until the new
    /// song is there to dissolve into.
    held: bool,
    held_since: u64,
    written: i64,
    played: i64,
    ahead_told: u64,
    /// When what is kept ahead started growing again; see [target_bytes].
    grow_since: u64,
    timing: pa_timing_info,
    drain: libc::pthread_t,
    draining: AtomicBool,
    fd: c_int,
    clocked: bool,
    to_square: bool,
}

impl pa_stream {
    fn cap(&self) -> usize {
        self.ring.len()
    }

    /// The first [n] bytes waiting in the ring, copied out.
    fn peek(&self, n: usize) -> Vec<u8> {
        let mut out = vec![0u8; n];
        self.copy_out(&mut out);
        out
    }

    fn copy_out(&self, out: &mut [u8]) {
        let cap = self.cap();
        let first = out.len().min(cap - self.head);
        out[..first].copy_from_slice(&self.ring[self.head..self.head + first]);
        let rest = out.len() - first;
        out[first..].copy_from_slice(&self.ring[..rest]);
    }
}

fn op_new() -> *mut pa_operation {
    Box::into_raw(Box::new(pa_operation { _refs: 1 }))
}

unsafe fn post(m: *mut pa_threaded_mainloop, job: Job) {
    // SAFETY: the mainloop is alive (never freed) and its queue guarded by its lock.
    unsafe {
        (*m).lock.lock();
        (*m).jobs.push_back(job);
        (*m).lock.unlock();
    }
}

/* Takes out what is still to run for an object about to go: a job left for a
 * stream or a context Soloist has let go of ran on freed memory, and Soloist
 * died of it (SIGSEGV) moments after closing its audio driver, which is every
 * time playback moved to another device. */
unsafe fn purge(m: *mut pa_threaded_mainloop, owner: *mut c_void) {
    if m.is_null() {
        return;
    }
    // SAFETY: as in post.
    unsafe {
        (*m).lock.lock();
        (*m).jobs.retain(|j| j.owner() != owner);
        (*m).lock.unlock();
    }
}

extern "C" fn loop_main(arg: *mut c_void) -> *mut c_void {
    let m = arg.cast::<pa_threaded_mainloop>();
    // SAFETY: the mainloop outlives its thread (stop joins it).
    unsafe {
        (*m).lock.lock();
        while !(*m).stopping {
            while let Some(job) = (*m).jobs.pop_front() {
                job.run();
            }
            /* Wakes anyone in pa_threaded_mainloop_wait: callers loop on their
             * own condition, so a wake with nothing new is harmless, and it is
             * what lets a writer polling writable_size see the room the drain
             * made. */
            (*m).cond.broadcast();
            (*m).lock.unlock();
            sleep_us(5000);
            (*m).lock.lock();
        }
        (*m).lock.unlock();
    }
    null_mut()
}

// ---------------------------------------------------------- threaded mainloop

#[unsafe(no_mangle)]
pub extern "C" fn pa_threaded_mainloop_new() -> *mut pa_threaded_mainloop {
    let m = Box::into_raw(Box::new(pa_threaded_mainloop {
        lock: Lock::new_recursive(),
        cond: sys::Cond::new(),
        thread: 0,
        running: false,
        stopping: false,
        jobs: VecDeque::new(),
        api: pa_mainloop_api { userdata: null_mut() },
    }));
    // SAFETY: just made; the lock and condition are initialised in place.
    unsafe {
        (*m).lock.init_recursive();
        (*m).cond.init();
        (*m).api.userdata = m.cast();
    }
    m
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_start(m: *mut pa_threaded_mainloop) -> c_int {
    // SAFETY: a mainloop from pa_threaded_mainloop_new.
    unsafe {
        if (*m).running {
            return 0;
        }
        (*m).stopping = false;
        (*m).running = libc::pthread_create(&mut (*m).thread, ptr::null(), loop_main, m.cast()) == 0;
        if (*m).running { 0 } else { -1 }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_stop(m: *mut pa_threaded_mainloop) {
    // SAFETY: a mainloop from pa_threaded_mainloop_new.
    unsafe {
        if !(*m).running {
            return;
        }
        (*m).lock.lock();
        (*m).stopping = true;
        (*m).lock.unlock();
        libc::pthread_join((*m).thread, null_mut());
        (*m).running = false;
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_free(m: *mut pa_threaded_mainloop) {
    // SAFETY: a mainloop from pa_threaded_mainloop_new.
    unsafe {
        pa_threaded_mainloop_stop(m);
        (*m).lock.lock();
        (*m).jobs.clear();
        (*m).lock.unlock();
    }
    /* Not freed: a context or a stream let go of after their mainloop still
     * reaches it (to take their jobs out), and a few hundred bytes per audio
     * driver Soloist builds are nothing beside a crash. */
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_lock(m: *mut pa_threaded_mainloop) {
    // SAFETY: a mainloop from pa_threaded_mainloop_new.
    unsafe { (*m).lock.lock() }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_unlock(m: *mut pa_threaded_mainloop) {
    // SAFETY: as above.
    unsafe {
        (*m).lock.unlock();
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_signal(m: *mut pa_threaded_mainloop, _wait_for_accept: c_int) {
    // SAFETY: as above.
    unsafe { (*m).cond.broadcast() }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_wait(m: *mut pa_threaded_mainloop) {
    // SAFETY: as above; the caller holds the lock.
    unsafe { (*m).cond.wait_ms(&(*m).lock, 20) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_threaded_mainloop_get_api(m: *mut pa_threaded_mainloop) -> *mut pa_mainloop_api {
    // SAFETY: as above.
    unsafe { &raw mut (*m).api }
}

// -------------------------------------------------------------------- context

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_new(api: *mut pa_mainloop_api, _name: *const c_char) -> *mut pa_context {
    Box::into_raw(Box::new(pa_context {
        // SAFETY: the api of one of our mainloops.
        lp: unsafe { (*api).userdata.cast() },
        state: PA_CONTEXT_UNCONNECTED,
        state_cb: None,
        state_ud: null_mut(),
        stream: null_mut(),
    }))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_set_state_callback(
    c: *mut pa_context,
    cb: pa_context_notify_cb_t,
    ud: *mut c_void,
) {
    // SAFETY: a context from pa_context_new.
    unsafe {
        (*c).state_cb = cb;
        (*c).state_ud = ud;
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_connect(
    c: *mut pa_context,
    _server: *const c_char,
    _flags: c_int,
    _spawn_api: *const c_void,
) -> c_int {
    // SAFETY: a context from pa_context_new.
    unsafe {
        /* CONNECTING at once, as the real library: a caller reading the state
         * right after this call treats anything else as a failure. */
        (*c).state = PA_CONTEXT_CONNECTING;
        if let Some(cb) = (*c).state_cb {
            cb(c, (*c).state_ud);
        }
        post((*c).lp, Job::ContextState(c, PA_CONTEXT_READY));
    }
    0
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_disconnect(c: *mut pa_context) {
    // SAFETY: a context from pa_context_new.
    unsafe {
        (*c).state = PA_CONTEXT_TERMINATED;
        if let Some(cb) = (*c).state_cb {
            cb(c, (*c).state_ud);
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_get_state(c: *const pa_context) -> c_int {
    // SAFETY: a context from pa_context_new.
    unsafe { (*c).state }
}

#[unsafe(no_mangle)]
pub extern "C" fn pa_context_errno(_c: *const pa_context) -> c_int {
    0
}

/// Its jobs taken out, but the memory kept: a stream unreferenced after its
/// context still reads it.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_unref(c: *mut pa_context) {
    if c.is_null() {
        return;
    }
    // SAFETY: a context from pa_context_new.
    unsafe {
        purge((*c).lp, c.cast());
        (*c).state_cb = None;
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn pa_context_set_subscribe_callback(
    _c: *mut pa_context,
    _cb: pa_context_subscribe_cb_t,
    _ud: *mut c_void,
) {
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_subscribe(
    c: *mut pa_context,
    _mask: c_int,
    cb: pa_context_success_cb_t,
    ud: *mut c_void,
) -> *mut pa_operation {
    // SAFETY: a context from pa_context_new.
    unsafe { post((*c).lp, Job::ContextSuccess(c, cb, ud)) };
    op_new()
}

unsafe fn sink_input_info(ctx: *mut pa_context, cb: pa_sink_input_info_cb_t, ud: *mut c_void) {
    let Some(cb) = cb else { return };
    // SAFETY: the context is alive (purge), its stream too (unref clears it).
    unsafe {
        let s = (*ctx).stream;
        if !s.is_null() {
            let mut info: pa_sink_input_info = core::mem::zeroed();
            info.name = c"Soloist".as_ptr();
            info.sample_spec = (*s).spec;
            info.channel_map.channels = (*s).spec.channels;
            info.volume = (*s).volume;
            info.corked = (*s).corked as c_int;
            info.has_volume = 1;
            info.volume_writable = 1;
            cb(ctx, &info, 0, ud);
        }
        cb(ctx, ptr::null(), 1, ud);
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_get_sink_input_info(
    c: *mut pa_context,
    _idx: u32,
    cb: pa_sink_input_info_cb_t,
    ud: *mut c_void,
) -> *mut pa_operation {
    if cb.is_some() {
        // SAFETY: a context from pa_context_new.
        unsafe { post((*c).lp, Job::SinkInputInfo(c, cb, ud)) };
    }
    op_new()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_context_set_sink_input_volume(
    c: *mut pa_context,
    _idx: u32,
    v: *const pa_cvolume,
    cb: pa_context_success_cb_t,
    ud: *mut c_void,
) -> *mut pa_operation {
    // SAFETY: a context from pa_context_new; [v] null or a cvolume.
    unsafe {
        if !v.is_null() {
            if !(*c).stream.is_null() {
                (*(*c).stream).volume = *v;
            }
            /* 'V': u32 volume, PA_VOLUME_NORM (0x10000) being full volume. */
            send_u32(b'V', pa_cvolume_avg(v));
        }
        post((*c).lp, Job::ContextSuccess(c, cb, ud));
    }
    op_new()
}

// --------------------------------------------------------------------- volume

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_cvolume_avg(v: *const pa_cvolume) -> pa_volume_t {
    // SAFETY: null or a cvolume.
    let Some(v) = (unsafe { v.as_ref() }) else {
        return 0;
    };
    let n = (v.channels as usize).min(32);
    if n == 0 {
        return 0;
    }
    let sum: u64 = v.values[..n].iter().map(|&x| x as u64).sum();
    (sum / n as u64) as pa_volume_t
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_cvolume_set(
    v: *mut pa_cvolume,
    channels: c_uint,
    value: pa_volume_t,
) -> *mut pa_cvolume {
    let channels = channels.min(32) as usize;
    // SAFETY: a cvolume of the caller's.
    let cv = unsafe { &mut *v };
    cv.channels = channels as u8;
    cv.values[..channels].fill(value);
    v
}

// ------------------------------------------------------------------- proplist

#[unsafe(no_mangle)]
pub extern "C" fn pa_proplist_new() -> *mut pa_proplist {
    Box::into_raw(Box::new(pa_proplist { _unused: 0 }))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_proplist_free(p: *mut pa_proplist) {
    if !p.is_null() {
        // SAFETY: one from pa_proplist_new.
        drop(unsafe { Box::from_raw(p) });
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn pa_proplist_sets(_p: *mut pa_proplist, _k: *const c_char, _v: *const c_char) -> c_int {
    0
}

// ----------------------------------------------------------------------- misc

#[unsafe(no_mangle)]
pub extern "C" fn pa_strerror(_e: c_int) -> *const c_char {
    c"error".as_ptr()
}

#[unsafe(no_mangle)]
pub extern "C" fn pa_operation_get_state(_o: *const pa_operation) -> c_int {
    PA_OPERATION_DONE
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_operation_unref(o: *mut pa_operation) {
    if !o.is_null() {
        // SAFETY: one from op_new.
        drop(unsafe { Box::from_raw(o) });
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_gettimeofday(tv: *mut timeval) -> *mut timeval {
    // SAFETY: a timeval of the caller's, laid out as glibc's.
    unsafe { libc::gettimeofday(tv.cast(), null_mut()) };
    tv
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_timeval_diff(a: *const timeval, b: *const timeval) -> pa_usec_t {
    // SAFETY: two timevals of the caller's.
    let (a, b) = unsafe { (*a, *b) };
    let d = (a.tv_sec - b.tv_sec) * 1_000_000 + (a.tv_usec - b.tv_usec);
    d.unsigned_abs()
}

fn frame_size(s: &pa_sample_spec) -> usize {
    let bytes = match s.format {
        PA_SAMPLE_U8 | PA_SAMPLE_ALAW | PA_SAMPLE_ULAW => 1,
        PA_SAMPLE_S16LE | PA_SAMPLE_S16BE => 2,
        PA_SAMPLE_S24LE | PA_SAMPLE_S24BE => 3,
        _ => 4,
    };
    bytes * if s.channels != 0 { s.channels as usize } else { 1 }
}

fn usec_to_bytes(t: u64, s: &pa_sample_spec) -> usize {
    (t * s.rate as u64 / 1_000_000) as usize * frame_size(s)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_usec_to_bytes(t: pa_usec_t, s: *const pa_sample_spec) -> usize {
    // SAFETY: a sample spec of the caller's.
    usec_to_bytes(t, unsafe { &*s })
}

// ------------------------------------------------------------- dissolve setup

/* The dissolves the app asks for, from SQUARE_XFADE_CONF ("<most ahead ms>
 * <dissolve ms>"), read again at most once a second: changed in the app's
 * settings, they apply to the next song without Soloist being started again,
 * which stopped the music. The environment's values until the file says. */
struct Conf {
    most: i64,
    dissolve: i64,
    read: u64,
}
static CONF: Global<Conf> = Global::new(Conf {
    most: -1,
    dissolve: -1,
    read: 0,
});

fn read_conf() -> &'static Conf {
    // SAFETY: as the tail, with the mainloop lock held.
    let c = unsafe { &mut *CONF.get() };
    let t = now_us();
    if c.read != 0 && t - c.read < 1_000_000 {
        return c;
    }
    c.read = t;
    let Some(text) = env(c"SQUARE_XFADE_CONF").and_then(read_small::<64>) else {
        return c;
    };
    let (most, used) = sys::strtol(text.as_slice());
    let (dissolve, _) = sys::strtol(&text.as_slice()[used..]);
    if most >= 0 {
        c.most = most;
    }
    if dissolve >= 0 {
        c.dissolve = dissolve;
    }
    c
}

fn env_long(name: &core::ffi::CStr) -> i64 {
    env(name).map_or(0, |v| sys::strtol(v.to_bytes()).0)
}

fn conf_most() -> i64 {
    let c = read_conf();
    if c.most >= 0 {
        c.most
    } else {
        env_long(c"SQUARE_XFADE_MAX_MS")
    }
}

fn conf_dissolve() -> i64 {
    let c = read_conf();
    if c.dissolve >= 0 {
        c.dissolve
    } else {
        env_long(c"SQUARE_XFADE_MS")
    }
}

/// Kept ahead of what is heard: the longest dissolve asked for, half a second
/// over, and never less than the ring's own.
fn target_bytes(s: &pa_stream) -> usize {
    let mut ahead = conf_most().min(XFADE_CAP_MS) + 500;
    /* From a new stream or a flush, it grows a second for each second since,
     * from the ring's own: Soloist starts a song once it has filled what it
     * is offered, and offered a long crossfade's worth at once it fetched and
     * decoded that much before the first note, seconds on a slow network. By
     * the end of the song there is all the crossfade needs. */
    if s.grow_since != 0 {
        let grown = RING_MS + ((now_us() - s.grow_since) / 1000) as i64;
        ahead = ahead.min(grown);
    }
    ahead = ahead.max(RING_MS);
    usec_to_bytes(ahead as u64 * 1000, &s.spec).min(s.cap())
}

/// The app's word that the next cork is a skip, not a pause
/// (SQUARE_XFADE_FLAG, a file it creates just before and removes just after).
fn skipping() -> bool {
    match env(c"SQUARE_XFADE_FLAG") {
        // SAFETY: access(2) with a C string.
        Some(p) if !p.to_bytes().is_empty() => unsafe { libc::access(p.as_ptr(), libc::F_OK) == 0 },
        _ => false,
    }
}

/// The dissolve's length: what the app wrote in the flag for this change of
/// song (the skip fade, or the crossfade for a song ending), else the
/// default it started us with.
fn flag_ms() -> i64 {
    match env(c"SQUARE_XFADE_FLAG") {
        Some(p) if !p.to_bytes().is_empty() => read_small::<24>(p).map_or(0, |t| sys::strtol(t.as_slice()).0),
        _ => 0,
    }
}

fn xfade_bytes(s: &pa_stream) -> usize {
    let mut v = flag_ms();
    if v <= 0 {
        v = conf_dissolve();
    }
    if v <= 0 || s.spec.format != PA_SAMPLE_FLOAT32LE {
        return 0;
    }
    usec_to_bytes(v as u64 * 1000, &s.spec)
}

/// What is ahead of the old song, up to the dissolve's length, kept as the
/// tail. Returns whether there was any.
fn keep_tail(s: &pa_stream, want: usize) -> bool {
    drop_tail();
    if want == 0 || s.used == 0 {
        return false;
    }
    let mut n = s.used.min(want);
    n -= n % s.frame;
    if n == 0 {
        return false;
    }
    let t = tail();
    t.data = Some(s.peek(n));
    t.pos = 0;
    t.since = now_us();
    t.wait_new = true;
    true
}

// --------------------------------------------------------------------- stream

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_new_with_proplist(
    c: *mut pa_context,
    _name: *const c_char,
    ss: *const pa_sample_spec,
    _map: *const pa_channel_map,
    _p: *mut pa_proplist,
) -> *mut pa_stream {
    // SAFETY: a context from pa_context_new and a sample spec of the caller's.
    let spec = unsafe { *ss };
    let mut volume = pa_cvolume {
        channels: 0,
        values: [0; 32],
    };
    // SAFETY: a local cvolume.
    unsafe { pa_cvolume_set(&mut volume, spec.channels as c_uint, PA_VOLUME_NORM) };
    /* Room ahead for the longest dissolve the app may ask for: the rest of a
     * song ending under a crossfade is what is kept in here, offered as far
     * as the settings ask. */
    let cap = usec_to_bytes((XFADE_CAP_MS as u64 + 500) * 1000, &spec).max(1);
    let mut s = Box::new(pa_stream {
        ctx: c,
        state: 0,
        spec,
        frame: frame_size(&spec),
        state_cb: None,
        state_ud: null_mut(),
        started_cb: None,
        started_ud: null_mut(),
        underflow_cb: None,
        underflow_ud: null_mut(),
        corked: false,
        started: false,
        volume,
        ring: vec![0u8; cap],
        head: 0,
        used: 0,
        target: 0,
        held: false,
        held_since: 0,
        written: 0,
        played: 0,
        ahead_told: 0,
        grow_since: 0,
        // SAFETY: plain integers.
        timing: unsafe { core::mem::zeroed() },
        drain: 0,
        draining: AtomicBool::new(false),
        fd: -1,
        clocked: false,
        to_square: false,
    });
    s.target = target_bytes(&s);
    let s = Box::into_raw(s);
    // SAFETY: as above.
    unsafe {
        (*c).stream = s;
        sys::dprintf(
            2,
            c"SQPCM %d %u %u\n".as_ptr(),
            spec.format,
            spec.rate,
            spec.channels as c_uint,
        );
    }
    s
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_new(
    c: *mut pa_context,
    name: *const c_char,
    ss: *const pa_sample_spec,
    map: *const pa_channel_map,
) -> *mut pa_stream {
    // SAFETY: as pa_stream_new_with_proplist.
    unsafe { pa_stream_new_with_proplist(c, name, ss, map, null_mut()) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_set_state_callback(
    s: *mut pa_stream,
    cb: pa_stream_notify_cb_t,
    ud: *mut c_void,
) {
    // SAFETY: a stream from pa_stream_new.
    unsafe {
        (*s).state_cb = cb;
        (*s).state_ud = ud;
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_set_started_callback(
    s: *mut pa_stream,
    cb: pa_stream_notify_cb_t,
    ud: *mut c_void,
) {
    // SAFETY: as above.
    unsafe {
        (*s).started_cb = cb;
        (*s).started_ud = ud;
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_set_underflow_callback(
    s: *mut pa_stream,
    cb: pa_stream_notify_cb_t,
    ud: *mut c_void,
) {
    // SAFETY: as above.
    unsafe {
        (*s).underflow_cb = cb;
        (*s).underflow_ud = ud;
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_get_state(s: *const pa_stream) -> c_int {
    // SAFETY: as above.
    unsafe { (*s).state }
}

#[unsafe(no_mangle)]
pub extern "C" fn pa_stream_get_index(_s: *const pa_stream) -> u32 {
    0
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_is_corked(s: *const pa_stream) -> c_int {
    // SAFETY: as above.
    unsafe { ((*s).corked || (*s).held) as c_int }
}

/// Scales a block in place by the stream's volume, for the formats Soloist
/// can be expected to ask for (not used with the FIFO: the app applies it).
fn apply_volume(format: pa_sample_format_t, volume: &pa_cvolume, buf: &mut [u8]) {
    // SAFETY: a cvolume.
    let v = unsafe { pa_cvolume_avg(volume) };
    if v >= PA_VOLUME_NORM {
        return;
    }
    /* PulseAudio's volume is cubic: 0.5 of NORM is about -18 dB. */
    let lin = v as f32 / PA_VOLUME_NORM as f32;
    let gain = lin * lin * lin;
    match format {
        PA_SAMPLE_FLOAT32LE => {
            for x in buf.chunks_exact_mut(4) {
                let f = f32::from_le_bytes([x[0], x[1], x[2], x[3]]) * gain;
                x.copy_from_slice(&f.to_le_bytes());
            }
        }
        PA_SAMPLE_S16LE => {
            for x in buf.chunks_exact_mut(2) {
                let v = (i16::from_le_bytes([x[0], x[1]]) as f32 * gain) as i16;
                x.copy_from_slice(&v.to_le_bytes());
            }
        }
        PA_SAMPLE_S32LE => {
            for x in buf.chunks_exact_mut(4) {
                let v = (i32::from_le_bytes([x[0], x[1], x[2], x[3]]) as f64 * gain as f64) as i32;
                x.copy_from_slice(&v.to_le_bytes());
            }
        }
        _ => {}
    }
}

/// What goes to the app: float for Soloist's float and 32-bit streams, 16-bit
/// for 16-bit ones.
fn wire_encoding(s: &pa_stream) -> u32 {
    if s.spec.format == PA_SAMPLE_S16LE { 1 } else { 2 }
}

/// [buf] in the wire's encoding, in [out].
fn to_wire(format: pa_sample_format_t, buf: &[u8], out: &mut Vec<u8>) {
    out.clear();
    match format {
        PA_SAMPLE_S32LE => {
            for x in buf.chunks_exact(4) {
                let f = i32::from_le_bytes([x[0], x[1], x[2], x[3]]) as f32 / 2_147_483_648.0;
                out.extend_from_slice(&f.to_le_bytes());
            }
        }
        // Anything else Soloist is not known to ask for: to 16-bit where it can be.
        PA_SAMPLE_S16LE => out.extend_from_slice(&buf[..buf.len() & !1]),
        _ => {}
    }
}

/// The song being left, dissolving into [buf] (the new one, [n] bytes of it):
/// the old fades out as the new comes in, over what was kept of it. With
/// nothing new yet, it plays on alone a moment, then gives up. Returns the
/// bytes in [buf] now.
fn dissolve(s: &pa_stream, buf: &mut [u8], mut n: usize) -> usize {
    let t = tail();
    let Some(old) = t.data.as_ref() else { return n };
    let left = old.len() - t.pos;
    /* With nothing new yet, the old song goes on fading by itself: at once in
     * a skip (the new one is loading), and after a moment otherwise. */
    let alone = n == 0 && (s.held || t.closed || now_us() - t.since > 250_000);
    if alone {
        n = left.min(buf.len());
        buf[..n].fill(0);
    }
    if n == 0 {
        return 0;
    }
    let m = n.min(left);
    let ch = if s.spec.channels != 0 {
        s.spec.channels as usize
    } else {
        1
    };
    let total = (old.len() / s.frame).max(1);
    let done = t.pos / s.frame;
    let frames = m / s.frame;
    let old = &old[t.pos..t.pos + frames * s.frame];
    for f in 0..frames {
        let mix = (done + f) as f32 / total as f32;
        for c in 0..ch {
            let i = (f * ch + c) * 4;
            let new = f32::from_le_bytes([buf[i], buf[i + 1], buf[i + 2], buf[i + 3]]);
            let was = f32::from_le_bytes([old[i], old[i + 1], old[i + 2], old[i + 3]]);
            buf[i..i + 4].copy_from_slice(&(new * mix + was * (1.0 - mix)).to_le_bytes());
        }
    }
    t.pos += m;
    if t.pos >= t.data.as_ref().map_or(0, Vec::len) {
        drop_tail();
    }
    n
}

extern "C" fn drain_main(arg: *mut c_void) -> *mut c_void {
    let sp = arg.cast::<pa_stream>();
    // SAFETY: the stream outlives its drain thread (disconnect and unref join
    // it); its fields are read and written with the mainloop lock held, as
    // Soloist's calls do, except the block being handed on.
    unsafe {
        let m = (*(*sp).ctx).lp;
        let chunk = usec_to_bytes(10_000, &(*sp).spec).max((*sp).frame);
        let mut buf = vec![0u8; chunk];
        let mut wire: Vec<u8> = Vec::with_capacity(chunk);
        let mut next = now_us();
        (*m).lock.lock();
        while (*sp).draining.load(Ordering::Acquire) {
            let s = &mut *sp;
            let mut n = 0;
            let mut heard_new = false;
            /* Held for a change of song that never came (five seconds: a
             * Connect play can take a couple): it was a pause. */
            if s.held && now_us() - s.held_since > 5_000_000 {
                s.held = false;
                s.corked = true;
                drop_tail();
                if s.to_square {
                    send(b'P', &[]);
                }
            }
            if !s.corked && s.used != 0 && !(s.held && tail().data.is_some()) {
                n = s.used.min(chunk);
                n -= n % s.frame;
                s.copy_out(&mut buf[..n]);
                s.head = (s.head + n) % s.cap();
                s.used -= n;
                if n != 0 && tail().wait_new {
                    tail().wait_new = false;
                    heard_new = true;
                }
            }
            if !s.corked {
                n = dissolve(s, &mut buf, n);
            }
            // What the hand-off needs, read while the lock is still held.
            let used = s.used;
            let (to_square, fd, spec, frame, volume) = (s.to_square, s.fd, s.spec, s.frame, s.volume);
            let tell_ahead = to_square && n != 0 && now_us() - s.ahead_told > 200_000;
            if tell_ahead {
                s.ahead_told = now_us();
            }
            (*m).lock.unlock();

            if n != 0 {
                if to_square {
                    /* With the FIFO the app applies the volume itself ('V'), at
                     * the output, so a change is heard at once and not after
                     * the audio already buffered on the way. */
                    if heard_new {
                        send(b'N', &[]);
                    }
                    /* How much music Soloist has given that is not heard yet,
                     * five times a second: how far ahead of the music its word
                     * on the song is (a song it announces is heard that much
                     * later). */
                    if tell_ahead {
                        let ms = used as u64 * 1000 / (spec.rate as u64 * frame as u64).max(1);
                        send_u32(b'L', ms as u32);
                    }
                    if spec.format == PA_SAMPLE_FLOAT32LE {
                        /* As Soloist made it: a 24-bit FLAC loses nothing in float. */
                        send(b'A', &buf[..n]);
                    } else {
                        to_wire(spec.format, &buf[..n], &mut wire);
                        send(b'A', &wire);
                    }
                } else {
                    apply_volume(spec.format, &volume, &mut buf[..n]);
                    if fd >= 0 {
                        write_all(fd, &buf[..n]);
                    }
                }
            }

            (*m).lock.lock();
            let s = &mut *sp;
            if n != 0 {
                s.played += n as i64;
                if !s.started {
                    s.started = true;
                    post(m, Job::StreamStarted(sp));
                }
            }
            if s.clocked || n == 0 {
                let step = if n != 0 {
                    n as u64 * 1_000_000 / (s.spec.rate as u64 * s.frame as u64).max(1)
                } else {
                    5000
                };
                (*m).lock.unlock();
                next += step;
                let t = now_us();
                if next > t {
                    sleep_us(next - t);
                } else {
                    next = t;
                }
                (*m).lock.lock();
            } else {
                next = now_us();
            }
        }
        (*m).lock.unlock();
    }
    null_mut()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_connect_playback(
    s: *mut pa_stream,
    _dev: *const c_char,
    _attr: *const c_void,
    flags: c_int,
    volume: *const pa_cvolume,
    _sync: *mut pa_stream,
) -> c_int {
    // SAFETY: a stream from pa_stream_new; [volume] null or a cvolume.
    unsafe {
        let st = &mut *s;
        if !volume.is_null() {
            st.volume = *volume;
        }
        st.corked = flags & PA_STREAM_START_CORKED != 0;
        if fifo() >= 0 {
            st.to_square = true;
            st.clocked = false;
            let mut h = [0u8; 12];
            h[..4].copy_from_slice(&st.spec.rate.to_le_bytes());
            h[4..8].copy_from_slice(&(st.spec.channels as u32).to_le_bytes());
            h[8..].copy_from_slice(&wire_encoding(st).to_le_bytes());
            send(b'H', &h);
            if !st.corked {
                send(b'R', &[]);
            }
        } else if let Some(fd) = env(c"SQUARE_PCM_FD").filter(|v| !v.to_bytes().is_empty()) {
            st.fd = sys::strtol(fd.to_bytes()).0 as c_int;
            st.clocked = false;
        } else {
            if let Some(path) = env(c"SQUARE_PCM_PATH").filter(|v| !v.to_bytes().is_empty()) {
                st.fd = libc::open(
                    path.as_ptr(),
                    libc::O_WRONLY | libc::O_CREAT | libc::O_TRUNC,
                    0o600,
                );
            }
            st.clocked = true;
        }
        st.draining.store(true, Ordering::Release);
        st.grow_since = now_us();
        libc::pthread_create(&mut st.drain, ptr::null(), drain_main, s.cast());
        st.state = PA_STREAM_CREATING;
        if let Some(cb) = st.state_cb {
            cb(s, st.state_ud);
        }
        post((*st.ctx).lp, Job::StreamState(s, PA_STREAM_READY));
    }
    0
}

/// Stops the drain thread, the mainloop lock let go of meanwhile if held.
unsafe fn stop_drain(s: *mut pa_stream, m: *mut pa_threaded_mainloop) {
    // SAFETY: a stream from pa_stream_new and its context's mainloop.
    unsafe {
        if m.is_null() || !(*s).draining.swap(false, Ordering::AcqRel) {
            return;
        }
        /* The drain takes the lock for each chunk: let go of it, if held. */
        let held = (*m).lock.unlock() == 0;
        libc::pthread_join((*s).drain, null_mut());
        if held {
            (*m).lock.lock();
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_disconnect(s: *mut pa_stream) -> c_int {
    // SAFETY: a stream from pa_stream_new.
    unsafe {
        /* Closed for a new context during a skip: what was ahead of the old
         * song dissolves into the next stream, and the app's output keeps
         * going. */
        let want = xfade_bytes(&*s);
        let transition = ((*s).held || skipping()) && want != 0;
        if transition && tail().data.is_none() {
            keep_tail(&*s, want);
            tail().closed = true;
        }
        if (*s).to_square && !transition {
            send(b'P', &[]);
        }
        stop_drain(s, (*(*s).ctx).lp);
        if (*s).fd >= 0 && env(c"SQUARE_PCM_FD").is_none() {
            libc::close((*s).fd);
        }
        (*s).fd = -1;
        (*s).state = PA_STREAM_TERMINATED;
        if let Some(cb) = (*s).state_cb {
            cb(s, (*s).state_ud);
        }
    }
    0
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_unref(s: *mut pa_stream) {
    if s.is_null() {
        return;
    }
    // SAFETY: a stream from pa_stream_new, not used by Soloist after this.
    unsafe {
        let m = if (*s).ctx.is_null() {
            null_mut()
        } else {
            (*(*s).ctx).lp
        };
        /* Let go of without a disconnect: the drain thread still reads it. */
        stop_drain(s, m);
        purge(m, s.cast());
        if !(*s).ctx.is_null() && (*(*s).ctx).stream == s {
            (*(*s).ctx).stream = null_mut();
        }
        drop(Box::from_raw(s));
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_writable_size(s: *const pa_stream) -> usize {
    // SAFETY: a stream from pa_stream_new; [target] is ours to update.
    unsafe {
        let s = s.cast_mut();
        (*s).target = target_bytes(&*s);
        let room = (*s).target.saturating_sub((*s).used);
        room - room % (*s).frame
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_write(
    s: *mut pa_stream,
    data: *const c_void,
    n: usize,
    free_cb: pa_free_cb_t,
    _offset: i64,
    _seek: c_int,
) -> c_int {
    // SAFETY: a stream from pa_stream_new and [n] bytes at [data].
    unsafe {
        let st = &mut *s;
        let p = if n == 0 {
            &[][..]
        } else {
            core::slice::from_raw_parts(data.cast::<u8>(), n)
        };
        /* Never dropped: PulseAudio takes a write past the writable size and
         * plays it, and a byte cut here is a click in the music. The ring
         * grows instead, unrolled into the new buffer. */
        if n > st.cap() - st.used {
            let mut cap = st.cap() * 2;
            while cap - st.used < n {
                cap *= 2;
            }
            let mut grown = vec![0u8; cap];
            st.copy_out(&mut grown[..st.used]);
            st.ring = grown;
            st.head = 0;
        }
        let cap = st.cap();
        let at = (st.head + st.used) % cap;
        let first = n.min(cap - at);
        st.ring[at..at + first].copy_from_slice(&p[..first]);
        st.ring[..n - first].copy_from_slice(&p[first..]);
        st.used += n;
        st.written += n as i64;
        if let Some(cb) = free_cb {
            cb(data.cast_mut());
        }
    }
    0
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_cork(
    s: *mut pa_stream,
    b: c_int,
    cb: pa_stream_success_cb_t,
    ud: *mut c_void,
) -> *mut pa_operation {
    // SAFETY: a stream from pa_stream_new.
    unsafe {
        let st = &mut *s;
        let b = b != 0;
        let lp = (*st.ctx).lp;
        if b && !st.corked && !st.held && xfade_bytes(st) != 0 && skipping() {
            /* A skip: the old song plays on, and will be the dissolve's tail. */
            st.held = true;
            st.held_since = now_us();
        } else if !b && st.held {
            st.held = false;
        } else {
            if st.to_square && st.corked != b {
                send(if b { b'P' } else { b'R' }, &[]);
            }
            if b {
                /* Paused mid-dissolve: the song left behind does not come back. */
                drop_tail();
            }
            st.corked = b;
            if !b {
                st.started = false;
            }
        }
        post(lp, Job::StreamSuccess(s, cb, ud));
    }
    op_new()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_flush(
    s: *mut pa_stream,
    cb: pa_stream_success_cb_t,
    ud: *mut c_void,
) -> *mut pa_operation {
    // SAFETY: a stream from pa_stream_new.
    unsafe {
        let st = &mut *s;
        st.grow_since = now_us();
        /* A flush while playing is a change of song (or a seek): what was
         * ahead of the old one is kept to dissolve into whatever comes next,
         * rather than dropped, which cut the music at the skip. */
        let want = xfade_bytes(st);
        drop_tail();
        if !st.corked || st.held {
            keep_tail(st, want);
        }
        /* What is dropped counts as read, as in PulseAudio, where a flush
         * moves the read index up to the write index. Left behind, the read
         * index lagged the written one by the ring's six seconds more at every
         * seek and skip, and Soloist, which reckons the position from the two,
         * said 0 at a pause well into the song. */
        st.played += st.used as i64;
        st.head = 0;
        st.used = 0;
        if st.to_square {
            send(b'F', &[]);
        }
        post((*st.ctx).lp, Job::StreamSuccess(s, cb, ud));
    }
    op_new()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_update_timing_info(
    s: *mut pa_stream,
    cb: pa_stream_success_cb_t,
    ud: *mut c_void,
) -> *mut pa_operation {
    // SAFETY: a stream from pa_stream_new.
    unsafe { post((*(*s).ctx).lp, Job::StreamSuccess(s, cb, ud)) };
    op_new()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pa_stream_get_timing_info(s: *mut pa_stream) -> *const pa_timing_info {
    // SAFETY: a stream from pa_stream_new; the info lives in it.
    unsafe {
        let st = &mut *s;
        st.timing = core::mem::zeroed();
        libc::gettimeofday((&raw mut st.timing.timestamp).cast(), null_mut());
        st.timing.synchronized_clocks = 1;
        st.timing.playing = (!st.corked && st.started) as c_int;
        st.timing.write_index = st.written;
        st.timing.read_index = st.played;
        &raw const st.timing
    }
}
