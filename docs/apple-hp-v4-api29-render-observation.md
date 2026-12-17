# V4 maintenance: interpret the offline presentation evidence

The installed V4 code 44 at `827de5d` was run twice on an authorized API 29
spare. Both real attempts failed in generation 1 at `S01 / SURFACE_DEADLINE`
at 1010 and 1003 ms. A and B each had release, exact Surface tag, stable bitmap
and own marker evidence (`116`), and both reported the actual successor release.
The old callback counts were all zero. The cover was never removed. These were
hardware and texture observations, not an Apple HP connection or a display pass.

The old callback ledger began after the current-owner and lifecycle checks.
The V4 code-45 follow-up adds evidence only to the offline fixture; the callback
Handler, 900 ms pair window, current identity checks, hardware selection, real
media PTS, Rust receipt and two-release limit are not altered.

* `listenerRaw` records entry to the captured binding's Java listener before
  its existing guards. `listenerEligible` counts entries accepted by those
  guards, before matching A. `listenerGateMask` is a union of facts sampled at
  entry: 1 old running owner, 2 different codec, 4 unpublished binding, 8
  different current target, 16 detached Surface, 32 inactive intent, 64 wrong
  callback Looper. These are not decoder errors or causes; the exact guards are
  still checked separately. `listenerAttemptNoncurrent` is a separate same-attempt
  counter for noncurrent bindings, not a receipt for this generation.
* `listenerRawA`, `listenerRawB`, `listenerRawOther`, and
  `listenerRawUnreleased` classify the original callback media PTS only. The
  current binding's recorded A original PTS being zero is `listenerAZero=1`;
  `0` means nonzero and `-1` means A was not released. An entry outside the
  pair deadline remains observable, but cannot qualify.
* The same existing video Handler is asked once after listener registration
  and once after each actual A/B release to run an observation (bits 1, 2, 4).
  The separate request, accepted, ran, timely and stale masks distinguish
  posting failure, not yet running as of the report, execution after the window,
  and execution with the wrong current target. In particular, bit 4 in
  `listenerPulseTimely` plus `listenerRaw=0` proves the Handler serviced a
  runnable after B while the proof was live, not that the codec's own event
  was queued, dispatched or will never arrive. A target mismatch refers to
  this app's binding; it does not identify a physical display or vendor buffer.

Android [documents](https://developer.android.com/reference/android/media/MediaCodec.OnFrameRenderedListener#onFrameRendered(android.media.MediaCodec,long,long))
that notifications can be delayed or batched and that per-frame delivery is
guaranteed only from Android 14 while the codec is executing. No tag or pixels
substitute for the original callback. These fields do not change the
success criterion and do not turn the code-44 failures into a pass.
