// SPDX-License-Identifier: GPL-3.0-or-later
#![deny(unsafe_op_in_unsafe_fn)]

mod connection;
mod decoder;

use apple_hp::{
    admission::Error,
    negotiation::SupportedVideo,
    presentation::{DecoderQueue, QueueError},
};
use connection::{Connection, Request};
use decoder::{Decoder, Offer, CLOSED, FAILED, OK, STALE, WAIT};
use std::{
    ffi::c_void,
    panic::{catch_unwind, AssertUnwindSafe},
    slice,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, MutexGuard, OnceLock,
    },
    time::Instant,
};
use zeroize::Zeroizing;

const MAX_INPUT_BYTES: usize = 8 * 1024 * 1024;
const MAX_CSD: usize = 66 * 1024;

#[derive(Default)]
struct Registry {
    serial: i64,
    active: Option<Arc<Session>>,
}

struct Session {
    id: i64,
    stopping: AtomicBool,
    source: Mutex<Option<Source>>,
    codec: Mutex<Decoder>,
}

enum Source {
    Remote(Connection),
    #[cfg(feature = "local-media-test")]
    Fixture {
        queue: DecoderQueue,
        parameters: [Vec<Vec<u8>>; 3],
    },
}

type SlotPrimitive = extern "C" fn(*mut c_void, usize, i64, i32) -> i32;
type CommitPrimitive = extern "C" fn(*mut c_void) -> i32;

static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

fn registry() -> &'static Mutex<Registry> {
    REGISTRY.get_or_init(Mutex::default)
}

fn active(id: i64) -> Option<Arc<Session>> {
    lock(registry())
        .active
        .as_ref()
        .filter(|s| s.id == id)
        .cloned()
}

fn new_session(create: impl FnOnce() -> Option<Source>) -> i64 {
    let mut r = lock(registry());
    if r.active.is_some() {
        return i64::from(STALE);
    }
    let Some(id) = r.serial.checked_add(1) else {
        return i64::from(CLOSED);
    };
    let Some(source) = create() else {
        return i64::from(FAILED);
    };
    r.serial = id;
    r.active = Some(Arc::new(Session {
        id,
        stopping: AtomicBool::new(false),
        source: Mutex::new(Some(source)),
        codec: Mutex::new(Decoder::default()),
    }));
    id
}

fn code_result<T>(fallback: T, action: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(action)).unwrap_or(fallback)
}

fn queue(source: &Source) -> Option<DecoderQueue> {
    match source {
        Source::Remote(conn) => conn.decoder().map(|(q, _size)| q),
        #[cfg(feature = "local-media-test")]
        Source::Fixture { queue, .. } => Some(queue.clone()),
    }
}

fn session_queue(id: i64) -> Result<(Arc<Session>, DecoderQueue), i32> {
    let s = active(id).ok_or(STALE)?;
    if s.stopping.load(Ordering::Acquire) {
        return Err(CLOSED);
    }
    let decoded = lock(&s.source).as_ref().and_then(queue).ok_or(WAIT)?;
    Ok((s, decoded))
}

fn with_decoder<T>(
    id: i64,
    run: impl FnOnce(&mut Decoder, &DecoderQueue) -> Result<T, i32>,
) -> Result<T, i32> {
    let (s, queue) = session_queue(id)?;
    let result = run(&mut lock(&s.codec), &queue);
    result
}

#[cfg(feature = "local-media-test")]
fn with_fixture_decoder<T>(
    id: i64,
    run: impl FnOnce(&mut Decoder, &DecoderQueue) -> Result<T, i32>,
) -> Result<T, i32> {
    let s = active(id).ok_or(STALE)?;
    if s.stopping.load(Ordering::Acquire) {
        return Err(CLOSED);
    }
    let q = match lock(&s.source).as_ref() {
        Some(Source::Fixture { queue, .. }) => queue.clone(),
        _ => return Err(STALE),
    };
    let result = run(&mut lock(&s.codec), &q);
    result
}

/// Validated JNI-boundary copy. Callers may not retain the view after this
/// native call or mutate it concurrently, and must supply a live allocation.
unsafe fn read<'a>(data: *const u8, len: usize, cap: usize) -> Option<&'a [u8]> {
    if data.is_null() || !(1..=cap).contains(&len) {
        return None;
    }
    // SAFETY: C uses local array storage or a bounded direct buffer from the
    // same synchronous JNI call; no pointer is retained or sent to a worker.
    Some(unsafe { slice::from_raw_parts(data, len) })
}

/// Callers own the direct ByteBuffer for the full synchronous JNI call and
/// must not alias the region while Rust is copying into it.
unsafe fn write<'a>(data: *mut u8, len: usize, cap: usize) -> Option<&'a mut [u8]> {
    if data.is_null() || !(1..=cap).contains(&len) {
        return None;
    }
    // SAFETY: the C adapter only supplies the exclusively dequeued slot or
    // its own direct CSD buffer, with checked address, capacity and no alias.
    Some(unsafe { slice::from_raw_parts_mut(data, len) })
}

fn terminal(result: Result<(), Error>) -> i32 {
    match result {
        Ok(()) | Err(Error::Cancelled) => 100,
        Err(Error::PinMismatch | Error::InvalidKeyReply) => 101,
        Err(
            Error::NotApple
            | Error::IncompatibleSecurity
            | Error::IncompatibleChallenge
            | Error::MissingHighPerformance,
        ) => 102,
        Err(Error::AuthenticationRejected | Error::InvalidAccount) => 103,
        Err(Error::NoControlPermission | Error::InvalidSessionSelection) => 104,
        Err(Error::MediaPortUnconfirmed) => 105,
        Err(Error::Deadline) => 106,
        Err(Error::EndpointNotAllowed) => 107,
        Err(Error::Transport(_)) => 108,
        Err(_) => 109,
    }
}

// All raw functions are private to the JNI library; the linker hides their
// C names. Java supplies validated explicit UI fields, not incoming intents.
#[no_mangle]
unsafe extern "C" fn pad_hp_open(
    endpoint: *const u8,
    endpoint_n: usize,
    pin: *const u8,
    pin_n: usize,
    account: *const u8,
    account_n: usize,
    password: *const u8,
    password_n: usize,
    codecs: i32,
) -> i64 {
    code_result(i64::from(FAILED), || {
        let input = || -> Option<Request> {
            if !(1..=3).contains(&codecs) {
                return None;
            }
            // SAFETY: stack/direct memory for this synchronous call.
            let endpoint = std::str::from_utf8(unsafe { read(endpoint, endpoint_n, 64)? })
                .ok()?
                .parse()
                .ok()?;
            let verified_pin = unsafe { read(pin, pin_n, 32)? }.try_into().ok()?;
            let account = Zeroizing::new(
                std::str::from_utf8(unsafe { read(account, account_n, 255)? })
                    .ok()?
                    .to_owned(),
            );
            let password = Zeroizing::new(unsafe { read(password, password_n, 512)? }.to_vec());
            Some(Request {
                endpoint,
                verified_pin,
                account,
                password,
                codecs: SupportedVideo {
                    avc: codecs & 1 != 0,
                    hevc: codecs & 2 != 0,
                },
            })
        };
        input().map_or(i64::from(FAILED), |request| {
            new_session(|| Connection::start(request).ok().map(Source::Remote))
        })
    })
}

#[no_mangle]
extern "C" fn pad_hp_status(id: i64) -> i32 {
    code_result(109, || {
        let Some(s) = active(id) else {
            return STALE;
        };
        let mut source = lock(&s.source);
        match source.as_mut() {
            Some(Source::Remote(conn)) => {
                if let Some(end) = conn.ended() {
                    return terminal(end);
                }
                let choices = conn.choices();
                if choices != 0 {
                    return 10 + i32::from(choices);
                }
                if conn.decoder().is_some() {
                    20
                } else {
                    1
                }
            }
            #[cfg(feature = "local-media-test")]
            Some(Source::Fixture { .. }) if !s.stopping.load(Ordering::Acquire) => 20,
            _ => 100,
        }
    })
}

#[no_mangle]
extern "C" fn pad_hp_choose(id: i64, code: i32) -> i32 {
    code_result(FAILED, || {
        let Some(s) = active(id) else {
            return STALE;
        };
        if s.stopping.load(Ordering::Acquire) || !(1..=2).contains(&code) {
            return STALE;
        }
        let mut guard = lock(&s.source);
        if let Some(Source::Remote(conn)) = guard.as_mut() {
            if conn.choose(code as u8) {
                return OK;
            }
        }
        STALE
    })
}

#[no_mangle]
extern "C" fn pad_hp_cancel(id: i64) {
    code_result((), || {
        if let Some(s) = active(id) {
            s.stopping.store(true, Ordering::Release);
            match lock(&s.source).as_ref() {
                Some(Source::Remote(conn)) => conn.cancel(),
                #[cfg(feature = "local-media-test")]
                Some(Source::Fixture { queue, .. }) => queue.retire_local_media_fixture(),
                _ => (),
            }
        }
    });
}

/// Call only after the codec worker has finished releasing its Surface and
/// its buffers. The network worker must have returned; never wait on Main.
#[no_mangle]
extern "C" fn pad_hp_retire(id: i64) -> i32 {
    code_result(FAILED, || {
        let Some(s) = active(id) else {
            return STALE;
        };
        let mut guard = lock(&s.source);
        if !s.stopping.load(Ordering::Acquire) {
            return WAIT;
        }
        if matches!(guard.as_ref(), Some(Source::Remote(c)) if c.ended().is_none()) {
            return WAIT;
        }
        let Some(source) = guard.take() else {
            return WAIT;
        };
        drop(guard);
        match source {
            Source::Remote(conn) => conn.retire(),
            #[cfg(feature = "local-media-test")]
            Source::Fixture { .. } => (),
        }
        let mut r = lock(registry());
        if r.active.as_ref().is_some_and(|x| x.id == id) {
            r.active = None;
        }
        OK
    })
}

#[no_mangle]
unsafe extern "C" fn pad_hp_offer(id: i64, out: *mut Offer) -> i32 {
    code_result(FAILED, || {
        if out.is_null() || !out.is_aligned() {
            return FAILED;
        }
        with_decoder(id, |bridge, queue| bridge.poll(queue)).map_or_else(
            |e| e,
            |event| {
                // SAFETY: JNI passes a local C struct of the same repr(C)
                // layout, used only for this return value.
                unsafe {
                    out.write(event);
                }
                OK
            },
        )
    })
}

#[no_mangle]
unsafe extern "C" fn pad_hp_csd(id: i64, lease: i64, kind: i32, dst: *mut u8, size: usize) -> i32 {
    code_result(FAILED, || {
        let Ok(kind) = u8::try_from(kind) else {
            return FAILED;
        };
        // SAFETY: JNI supplies a direct destination owned by the caller.
        let Some(dst) = (unsafe { write(dst, size, MAX_CSD) }) else {
            return FAILED;
        };
        with_decoder(id, |bridge, _| bridge.csd(lease, kind, dst)).map_or_else(|e| e, |n| n as i32)
    })
}

#[no_mangle]
extern "C" fn pad_hp_bind(id: i64, lease: i64) -> i64 {
    code_result(i64::from(FAILED), || {
        with_decoder(id, |bridge, queue| bridge.bind(queue, lease)).unwrap_or_else(i64::from)
    })
}

#[no_mangle]
unsafe extern "C" fn pad_hp_submit(
    id: i64,
    binding: i64,
    lease: i64,
    ptr: *mut u8,
    n: usize,
    context: *mut c_void,
    commit: Option<SlotPrimitive>,
) -> i32 {
    code_result(FAILED, || {
        let Some(commit) = commit else {
            return FAILED;
        };
        let copy = |bytes: &[u8]| {
            // SAFETY: JNI supplied an exclusively borrowed codec slot.
            // The mutable buffer view ends before queueInputBuffer is called.
            let dst = unsafe { write(ptr, n, MAX_INPUT_BYTES) }.ok_or(QueueError::Destination)?;
            dst.get_mut(..bytes.len())
                .ok_or(QueueError::Destination)?
                .copy_from_slice(bytes);
            Ok(())
        };
        with_decoder(id, |bridge, queue| {
            bridge.submit(queue, binding, lease, copy, |n, pts, sync| {
                primitive(commit(context, n, pts, i32::from(sync)))
            })
        })
        .map_or_else(|e| e, |()| OK)
    })
}

#[no_mangle]
extern "C" fn pad_hp_release_output(
    id: i64,
    binding: i64,
    pts: i64,
    context: *mut c_void,
    release: Option<CommitPrimitive>,
) -> i32 {
    code_result(FAILED, || {
        let Some(release) = release else {
            return FAILED;
        };
        with_decoder(id, |bridge, queue| {
            bridge.release(queue, binding, pts, || primitive(release(context)))
        })
        .map_or_else(|e| e, |()| OK)
    })
}

#[no_mangle]
extern "C" fn pad_hp_rendered(id: i64, binding: i64, pts: i64) -> i64 {
    code_result(i64::from(FAILED), || {
        with_decoder(id, |bridge, queue| bridge.on_rendered(queue, binding, pts))
            .unwrap_or_else(i64::from)
    })
}

#[no_mangle]
extern "C" fn pad_hp_reveal(
    id: i64,
    binding: i64,
    receipt: i64,
    context: *mut c_void,
    apply: Option<CommitPrimitive>,
) -> i32 {
    code_result(FAILED, || {
        let Some(apply) = apply else {
            return FAILED;
        };
        // Main never waits for the registry, connection or decoder worker.
        // The C callback is the short actual local UI commit, not IO.
        let s = {
            let Ok(r) = registry().try_lock() else {
                return WAIT;
            };
            let Some(s) = r.active.as_ref().filter(|s| s.id == id).cloned() else {
                return STALE;
            };
            s
        };
        if s.stopping.load(Ordering::Acquire) {
            return CLOSED;
        }
        let q = {
            let Ok(source) = s.source.try_lock() else {
                return WAIT;
            };
            let Some(q) = source.as_ref().and_then(|source| match source {
                Source::Remote(conn) => conn.try_decoder(),
                #[cfg(feature = "local-media-test")]
                Source::Fixture { queue, .. } => Some(queue.clone()),
            }) else {
                return WAIT;
            };
            q
        };
        let proof = {
            let Ok(dec) = s.codec.try_lock() else {
                return WAIT;
            };
            let Some(proof) = dec.rendered_receipt(binding, receipt) else {
                return STALE;
            };
            proof
        };
        let mut result = FAILED;
        if q.with_current_on_main(proof, Instant::now(), || {
            result = apply(context);
        }) {
            if result == OK {
                OK
            } else {
                FAILED
            }
        } else {
            WAIT
        }
    })
}

#[cfg(feature = "local-media-test")]
#[no_mangle]
extern "C" fn pad_hp_fixture_release_output(
    id: i64,
    binding: i64,
    pts: i64,
    consumed_first: i64,
    context: *mut c_void,
    release: Option<CommitPrimitive>,
) -> i64 {
    code_result(i64::from(FAILED), || {
        let Some(release) = release else {
            return i64::from(FAILED);
        };
        with_fixture_decoder(id, |d, q| {
            d.release_fixture(q, binding, pts, consumed_first, || {
                primitive(release(context))
            })
        })
        .unwrap_or_else(i64::from)
    })
}

#[cfg(feature = "local-media-test")]
#[no_mangle]
extern "C" fn pad_hp_fixture_rendered(id: i64, binding: i64, pts: i64, released: i64) -> i64 {
    code_result(i64::from(FAILED), || {
        with_fixture_decoder(id, |d, q| d.fixture_rendered(q, binding, pts, released))
            .unwrap_or_else(i64::from)
    })
}

#[cfg(feature = "local-media-test")]
#[no_mangle]
extern "C" fn pad_hp_fixture_reveal(
    id: i64,
    binding: i64,
    receipt_a: i64,
    visible_release: i64,
    context: *mut c_void,
    apply: Option<CommitPrimitive>,
) -> i32 {
    code_result(FAILED, || {
        let Some(apply) = apply else {
            return FAILED;
        };
        let s = {
            let Ok(r) = registry().try_lock() else {
                return WAIT;
            };
            let Some(s) = r.active.as_ref().filter(|s| s.id == id).cloned() else {
                return STALE;
            };
            s
        };
        if s.stopping.load(Ordering::Acquire) {
            return CLOSED;
        }
        let q = {
            let Ok(source) = s.source.try_lock() else {
                return WAIT;
            };
            let Some(Source::Fixture { queue, .. }) = source.as_ref() else {
                return STALE;
            };
            queue.clone()
        };
        let (proof, visible) = {
            let Ok(d) = s.codec.try_lock() else {
                return WAIT;
            };
            let Some(proof) = d.fixture_receipt(binding, receipt_a, visible_release) else {
                return STALE;
            };
            proof
        };
        let mut result = FAILED;
        let result_of_gate =
            q.with_current_local_fixture_pair_on_main(proof, visible, Instant::now(), || {
                if s.stopping.load(Ordering::Acquire) {
                    result = CLOSED;
                    return false;
                }
                result = apply(context);
                result == OK
            });
        result_of_gate.map_or_else(decoder::code, |_| result)
    })
}

#[no_mangle]
extern "C" fn pad_hp_current(id: i64, binding: i64) -> i32 {
    code_result(FAILED, || {
        with_decoder(id, |b, q| Ok(i32::from(b.current(q, binding)))).unwrap_or_else(|e| e)
    })
}

#[no_mangle]
extern "C" fn pad_hp_retire_codec(id: i64, binding: i64) -> i32 {
    code_result(FAILED, || {
        with_decoder(id, |b, q| Ok(i32::from(b.retire(q, binding)))).unwrap_or_else(|e| e)
    })
}

#[no_mangle]
extern "C" fn pad_hp_bad_format(id: i64, lease: i64) -> i32 {
    code_result(FAILED, || {
        with_decoder(id, |b, q| Ok(i32::from(b.reject_format(q, lease)))).unwrap_or_else(|e| e)
    })
}

fn primitive(result: i32) -> Result<(), QueueError> {
    if result == OK {
        Ok(())
    } else {
        Err(QueueError::Platform)
    }
}

// This is only linked into the separate test-enabled app build. It never
// creates a connection, does not receive credentials, and has no input owner.
#[cfg(feature = "local-media-test")]
#[no_mangle]
unsafe extern "C" fn pad_hp_fixture(
    sps: *const u8,
    sps_n: usize,
    pps: *const u8,
    pps_n: usize,
) -> i64 {
    code_result(i64::from(FAILED), || {
        // SAFETY: fixed JNI buffers owned by the same call.
        let (Some(sps), Some(pps)) = (unsafe { read(sps, sps_n, 16_384) }, unsafe {
            read(pps, pps_n, 16_384)
        }) else {
            return i64::from(FAILED);
        };
        if sps[0] & 31 != 7 || pps[0] & 31 != 8 {
            return i64::from(FAILED);
        }
        new_session(|| {
            Some(Source::Fixture {
                queue: DecoderQueue::new_local_media_fixture(),
                parameters: [vec![sps.to_vec()], vec![pps.to_vec()], vec![]],
            })
        })
    })
}

#[cfg(feature = "local-media-test")]
#[no_mangle]
unsafe extern "C" fn pad_hp_feed_fixture(
    id: i64,
    bytes: *const u8,
    size: usize,
    pts: i64,
    sync: i32,
    generation: i64,
) -> i32 {
    code_result(FAILED, || {
        use apple_hp::{access_units::AccessUnit, secure_video::Codec};
        let Some(s) = active(id) else {
            return STALE;
        };
        let guard = lock(&s.source);
        let Some(Source::Fixture { queue, parameters }) = guard.as_ref() else {
            return STALE;
        };
        if !(1..=2).contains(&generation)
            || s.stopping.load(Ordering::Acquire)
            || !(0..=2_000_000).contains(&pts)
            || !(0..=1).contains(&sync)
        {
            return STALE;
        }
        // SAFETY: direct ByteBuffer copied into the Rust queue synchronously.
        let Some(annex_b) = (unsafe { read(bytes, size, 65_536) }) else {
            return FAILED;
        };
        if !annex_b.starts_with(&[0, 0, 0, 1]) {
            return FAILED;
        }
        let now = Instant::now();
        i32::from(queue.offer_local_media_fixture(
            AccessUnit {
                codec: Codec::Avc,
                parameters,
                annex_b,
                generation: generation as u64,
                pts_us: pts,
                first_arrival: now,
                sync_candidate: sync != 0,
            },
            now,
        ))
    })
}

#[cfg(all(test, feature = "local-media-test"))]
mod tests {
    use super::*;
    use std::{mem::MaybeUninit, ptr, sync::atomic::AtomicUsize};

    static COMMITS: AtomicUsize = AtomicUsize::new(0);
    static TEST_REGISTRY: Mutex<()> = Mutex::new(());

    extern "C" fn input(_: *mut c_void, size: usize, pts: i64, sync: i32) -> i32 {
        if size == 6 && pts == 0 && sync == 1 {
            COMMITS.fetch_add(1, Ordering::Relaxed);
            OK
        } else {
            FAILED
        }
    }

    extern "C" fn commit(_: *mut c_void) -> i32 {
        COMMITS.fetch_add(1, Ordering::Relaxed);
        OK
    }

    #[test]
    fn one_bridge_binding_needs_actual_release_before_receipt_and_stop_revokes_it() {
        let _only = TEST_REGISTRY.lock().unwrap();
        COMMITS.store(0, Ordering::Relaxed);
        let sps = [0x67, 1_u8];
        let pps = [0x68, 2_u8];
        let data = [0, 0, 0, 1, 0x65, 0x80];
        let no_context = ptr::null_mut();
        // SAFETY: these are fixed local buffers and the scope of each
        // contiguous allocation outlives its synchronous test call.
        unsafe {
            let id = pad_hp_fixture(sps.as_ptr(), sps.len(), pps.as_ptr(), pps.len());
            assert!(id > 0);
            assert_eq!(
                pad_hp_fixture(sps.as_ptr(), sps.len(), pps.as_ptr(), pps.len()),
                i64::from(STALE)
            );
            assert_eq!(pad_hp_status(id), 20);
            assert_eq!(
                pad_hp_feed_fixture(id, data.as_ptr(), data.len(), 0, 1, 1),
                OK
            );

            let mut output = MaybeUninit::<Offer>::uninit();
            assert_eq!(pad_hp_offer(id, output.as_mut_ptr()), OK);
            let offer = output.assume_init();
            assert_eq!(offer.codec, 0);
            assert!(offer.format > 0);
            assert_eq!(offer.len, 6);
            let mut target = [0_u8; 16];
            assert_eq!(
                pad_hp_csd(id, offer.lease, 0, target.as_mut_ptr(), target.len()),
                6
            );
            assert_eq!(&target[..6], &[0, 0, 0, 1, 0x67, 1]);
            let binding = pad_hp_bind(id, offer.lease);
            assert!(binding > 0);
            assert_eq!(
                pad_hp_submit(
                    id,
                    binding,
                    offer.lease,
                    target.as_mut_ptr(),
                    target.len(),
                    no_context,
                    Some(input)
                ),
                OK
            );
            assert_eq!(&target[..6], &data);
            assert_eq!(COMMITS.load(Ordering::Relaxed), 1);
            assert!(pad_hp_rendered(id, binding, 0) < 0);
            assert!(pad_hp_release_output(id, binding + 1, 0, no_context, Some(commit)) < 0);
            assert_eq!(
                pad_hp_release_output(id, binding, 0, no_context, Some(commit)),
                OK
            );
            assert!(pad_hp_release_output(id, binding, 0, no_context, Some(commit)) < 0);
            let receipt = pad_hp_rendered(id, binding, 0);
            assert!(receipt > 0);
            assert_eq!(
                pad_hp_reveal(id, binding, receipt, no_context, Some(commit)),
                OK
            );
            assert_eq!(COMMITS.load(Ordering::Relaxed), 3);
            pad_hp_cancel(id);
            assert_eq!(
                pad_hp_reveal(id, binding, receipt, no_context, Some(commit)),
                CLOSED
            );
            assert_eq!(pad_hp_retire(id), OK);
            let next = pad_hp_fixture(sps.as_ptr(), sps.len(), pps.as_ptr(), pps.len());
            assert!(next > id);
            assert_eq!(
                pad_hp_reveal(id, binding, receipt, no_context, Some(commit)),
                STALE
            );
            pad_hp_cancel(next);
            assert_eq!(pad_hp_retire(next), OK);
            assert_eq!(COMMITS.load(Ordering::Relaxed), 3);
        }
    }

    extern "C" fn valid_fixture_input(_: *mut c_void, size: usize, pts: i64, _: i32) -> i32 {
        if size == 6 && pts >= 0 {
            OK
        } else {
            FAILED
        }
    }

    extern "C" fn predicate_not_ready(_: *mut c_void) -> i32 {
        WAIT
    }

    fn fixture_sample(id: i64, binding: i64, pts: i64, generation: i64) -> i64 {
        let bytes = [0, 0, 0, 1, 0x65, 0x80];
        let mut offer = MaybeUninit::<Offer>::uninit();
        let mut dst = [0; 16];
        // SAFETY: all the fixed local allocations outlive their synchronous
        // FFI calls. The successful offer fills every field.
        unsafe {
            assert_eq!(
                pad_hp_feed_fixture(
                    id,
                    bytes.as_ptr(),
                    bytes.len(),
                    pts,
                    i32::from(binding == 0),
                    generation
                ),
                OK
            );
            assert_eq!(pad_hp_offer(id, offer.as_mut_ptr()), OK);
            let offer = offer.assume_init();
            assert_eq!(offer.pts, pts);
            let binding = if binding == 0 {
                pad_hp_bind(id, offer.lease)
            } else {
                binding
            };
            assert!(binding > 0);
            assert_eq!(
                pad_hp_submit(
                    id,
                    binding,
                    offer.lease,
                    dst.as_mut_ptr(),
                    dst.len(),
                    ptr::null_mut(),
                    Some(valid_fixture_input)
                ),
                OK
            );
            assert_eq!(&dst[..6], &bytes);
            binding
        }
    }

    #[test]
    fn fixture_bridge_joins_late_a_only_to_independently_released_current_b() {
        let _only = TEST_REGISTRY.lock().unwrap();
        COMMITS.store(0, Ordering::Relaxed);
        let sps = [0x67, 1];
        let pps = [0x68, 2];
        let context = ptr::null_mut();
        // SAFETY: input CSD lives through the synchronous native creation.
        let id = unsafe { pad_hp_fixture(sps.as_ptr(), sps.len(), pps.as_ptr(), pps.len()) };
        assert!(id > 0);
        let binding = fixture_sample(id, 0, 0, 1);
        let a = pad_hp_fixture_release_output(id, binding, 0, 0, context, Some(commit));
        assert!(a > 0);
        fixture_sample(id, binding, 33_333, 1);
        assert_eq!(
            pad_hp_fixture_release_output(id, binding, 33_333, 0, context, Some(commit)),
            i64::from(STALE)
        );
        assert_eq!(
            pad_hp_fixture_release_output(id, binding, 33_333, a + 100, context, Some(commit)),
            i64::from(STALE)
        );
        let b = pad_hp_fixture_release_output(id, binding, 33_333, a, context, Some(commit));
        assert!(b > a);
        fixture_sample(id, binding, 66_667, 1);
        assert_eq!(
            pad_hp_fixture_release_output(id, binding, 66_667, a, context, Some(commit)),
            i64::from(STALE)
        );
        assert_eq!(COMMITS.load(Ordering::Relaxed), 2);
        assert_eq!(
            pad_hp_fixture_rendered(id, binding, 33_333, b),
            i64::from(STALE)
        );
        assert_eq!(
            pad_hp_fixture_rendered(id, binding, 33_333_000, a),
            i64::from(STALE)
        );
        assert_eq!(
            pad_hp_fixture_rendered(id, binding + 10, 0, a),
            i64::from(STALE)
        );
        assert_eq!(
            pad_hp_fixture_reveal(id, binding, a, b, context, Some(commit)),
            STALE
        );
        assert_eq!(pad_hp_fixture_rendered(id, binding, 0, a), a);
        assert_eq!(
            pad_hp_fixture_reveal(id, binding, a, a, context, Some(commit)),
            STALE
        );
        assert_eq!(
            pad_hp_fixture_reveal(id, binding, a, b, context, Some(predicate_not_ready)),
            WAIT
        );
        assert_eq!(COMMITS.load(Ordering::Relaxed), 2);
        assert_eq!(
            pad_hp_fixture_reveal(id, binding, a, b, context, Some(commit)),
            OK
        );
        assert_eq!(
            pad_hp_fixture_reveal(id, binding, a, b, context, Some(commit)),
            STALE
        );
        assert_eq!(COMMITS.load(Ordering::Relaxed), 3);

        // A genuine new generation cannot consume a late receipt from the previous binding.
        assert_eq!(pad_hp_retire_codec(id, binding), OK);
        let next = fixture_sample(id, 0, 400_000, 2);
        let new_a = pad_hp_fixture_release_output(id, next, 400_000, 0, context, Some(commit));
        assert!(new_a > b && next != binding);
        assert_eq!(pad_hp_fixture_rendered(id, next, 0, a), i64::from(STALE));
        assert_eq!(pad_hp_fixture_rendered(id, next, 400_000, new_a), new_a);
        fixture_sample(id, next, 433_333, 2);
        assert_eq!(
            pad_hp_fixture_release_output(id, next, 433_333, new_a, context, Some(commit)),
            i64::from(STALE)
        );
        assert_eq!(
            pad_hp_fixture_reveal(id, next, new_a, new_a, context, Some(commit)),
            OK
        );
        pad_hp_cancel(id);
        assert_eq!(
            pad_hp_fixture_reveal(id, next, new_a, new_a, context, Some(commit)),
            CLOSED
        );
        assert_eq!(pad_hp_retire(id), OK);
        assert_eq!(COMMITS.load(Ordering::Relaxed), 5);
    }
}
