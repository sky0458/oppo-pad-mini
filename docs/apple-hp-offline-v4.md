# Offline Android callback audit, v4

This isolated app (io.github.externalvnc.applehp.lab.v4) has no networking,
uses the same generated 720p30 asset, and keeps the complete v3 acceptance
gate. It is a local diagnostic for this hardware, not an Apple HP test or
an end-to-end result. The old packages are not replaced.

## What is known

The API 29 v3 device reached evidence 119: hardware selection and output
format, a real output buffer and release, then an exact positive
SurfaceTexture tag and stable, expected generated pixels. The last actual
release had evidence 116 (release + tag + readback + marker). Java received
at least one real listener event on the active codec but discarded it before
the Rust receipt gate. V3 merges callbacks for a different PTS and callbacks
observed after the sole candidate expires. The log cannot distinguish the
two, prove what unit the device returned for those events, or report a pass.

[Android 10 ACodec](https://android.googlesource.com/platform/frameworks/av/+/android-10.0.0_r47/media/libstagefright/ACodec.cpp#6438)
tracks the original media time in microseconds separately from the Surface
tag in nanoseconds. In its non-tunneled fence path, the same GraphicBuffer
must be dequeued and tracked by handle, and its release fence must signal:
[ACodec](https://android.googlesource.com/platform/frameworks/av/+/android-10.0.0_r47/media/libstagefright/ACodec.cpp#1421),
[FrameRenderTracker](https://android.googlesource.com/platform/frameworks/av/+/android-10.0.0_r47/media/libstagefright/FrameRenderTracker.cpp#50).
The standard [TextureView consumer](https://android.googlesource.com/platform/frameworks/base/+/android-10.0.0_r47/libs/hwui/surfacetexture/ImageConsumer.cpp#225)
releases the previously latched image when a subsequent image is consumed.
The [Java API handler](https://android.googlesource.com/platform/frameworks/base/+/android-10.0.0_r47/media/java/android/media/MediaCodec.java#1704)
dispatches media-time-us and system-nano without conversion. The API 29
listener is advisory: it may be delayed, batched or absent. These are
reference behaviors, not a claim about which internal path the tested vendor
actually executed or that exactly one successor will generate a callback.

## Trace for one normal button attempt

The worker observes at most twelve successful submissions and twelve
successful releases of synthetic samples per codec binding. The first
twelve are not overwritten; counters saturate at 255. These observational values never leave the device
unless an operator reads the one app-local HPOfflineQA result. They add no
retries, do not change surface output and are never used to admit a callback.

| Counter | Observation |
|---|---|
| cbCur | The callback's PTS exactly matches the one still-current sample in Java before the existing Rust gate. |
| cbExp / cbExpConsumedNz900 | Exact PTS of the latest recorded sample, but its short sample window has ended with no successor released. The second number is its distinct nonzero, marker-verified subset arriving in the same 900 ms conservative observed window. |
| cbOld / cbOldAge240 | Exact older PTS; second count is for its release-observation age of at least 240 ms. |
| cbOldDistinct / cbOldDistinctNonZero | Number of distinct older exact samples and distinct nonzero older samples. Repeated zeros alone cannot establish preserved per-frame PTS. |
| cbOldConsumed1 / cbOldConsumed2p | An exact older PTS whose own generated marker was verified before this callback observation, after one / at least two later actual releases. These are counts of observed ordering, not GraphicBuffer handles. |
| cbOldConsumed1Nz900 / cbOldConsumed2pNz900 | Distinct samples meeting **all** these criteria on the same callback: original nonzero PTS, that frame's own verified marker, exactly one / at least two real successor releases, and Java observed the callback at most 900 ms after its original pre-submit time. This leaves headroom in the existing 1 s Rust window, but is not a native acceptance receipt. |
| cbNsLike / cbTagLike | Non-exact value resembles a recorded PTS multiplied by 1000 or a Surface tag (raw or divided by 1000). Never used to coerce units; either counter can be raised on an ambiguous non-exact value. |
| cbUnknown / cbOverflow / cbSubmitOverflow | Neither exact nor a recorded unit/tag lookalike; releases and submissions not recorded beyond their fixed cap. Do not interpret joint counters after either type of overflow. |
| cbHandlerLate50 / cbSysClockInvalid | Callback reported system time was at least about 50 ms earlier than this handler observation, or not plausible. System time is not a PTS or an acceptance input. |

No raw time, identifiers, pixels, media, host, or credential is recorded by
this audit. Retain the earlier evidence/surfaceTrace fields to identify
native receipt rejection or failure before the actual readback. Nonzero
joint one-successor counts with no current exact callback support trying
one successor in a later prototype. Only the two-or-more count suggests
that one might not be enough. If the last frame matches without any
successor but arrives late, investigate dispatch timing first. Unit/tag
lookalikes or unmatched values instead call for inspecting PTS mapping,
not for widening the receipt gate.

## Two-stage design to review, not used by this APK

1. Under the cover, successfully release A through the real, still-authorized
   Rust codec owner. Preserve its unique native release handle and
   (session identity, native binding/epoch, codec/target identity, fixture
   generation, release ordinal, original PTS, independent positive tag).
   The current JNI result is only a status: the future fixture-specific
   bridge must expose or look up the existing Rust release ticket identifying
   that successful release. Do not infer a ticket from PTS or from a picture.
   Capture A's own stable tag/readback marker under that exact owner. Skip the
   successor if a real A callback already allows the existing single-frame
   path to complete.
2. Keep the cover up. If A was consumed but has not received its codec
   callback, authorize at most one actual successor B, inside the same
   original generation/Rust deadline. A and B have distinct release tickets,
   ordinal, original PTS and tag. If a callback later contains A's exact
   original PTS on the same actual codec, resolve it to A's native record
   to complete A's proof; B's callback cannot stand in for A's. An old,
   duplicate, unknown, wrong-unit or expired callback is never corrected
   or substituted. A callback arriving before a successor is still legal
   with the same scope; do not assume callbacks have one universal order.
3. If B is the intended visible frame, it must have its **own** successful
   Rust release, exact stable contemporaneous tag and its own expected
   readback marker, plus fresh checks at the final Main commit. A's proof is
   not permission to expose an arbitrary B. The proposed fixture-specific
   commit takes both recorded Rust tickets, checks that A's genuine render
   receipt and B's confirmed real release are still current to the same
   binding, then requires B's actual tag and active intent/target in the
   short reveal fence. It does not claim B had a codec callback unless it
   did. B is never a substitute for A and A's marker is never B's.
4. No queue TTL or existing Rust render window is extended; do not reorder
   the generic Rust latest-frame state for this local test. Scope mismatch,
   deadline, cancellation, overflow of two slots, or any unexplained surface
   advance are fail-closed. A second generation and safe codec/native
   retirement are still independent acceptance steps. If no callback
   arrives within this bound, leave the cover up and report the failure.

The separate host model in scripts/validation is not in the APK. It exercises
late join, current sampling, mismatches, stale identities, expiry and overflow
using trusted boundary inputs in the model only. It neither captures real
pixels nor runs the codec. First obtain the v4 event-ordering result; any
actual implementation of the two-stage fixture acceptance needs its own review.
