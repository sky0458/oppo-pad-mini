# Offline Apple HP Android verification, v3

This build uses the same generated 720p30 AVC asset and keeps the hardware
capability and two-generation verification gates from
[the v2 offline build](apple-hp-offline-v2.md). The isolated application ID
is io.github.externalvnc.applehp.lab.v3. It has no network entry or permission;
it installs alongside earlier packages even when separately test-signed.

The API 29 v2 test reached checked hardware decode, validated output geometry,
release to the bound Surface and a correlated real codec callback, but failed
waiting for an exact SurfaceTexture timestamp. This result does not identify
a vendor timestamp defect or establish actual TextureView consumption.

The offline probe holds one active tagged output per codec at a time for at
most 240 ms. It passes a positive monotonic timestamp to the Surface, leaving
the original media PTS for the actual codec callback and Rust receipt. After
a real release it schedules a Main-thread readback independently of that
callback. The Android 10 implementation can apply a pending layer update
during the readback, and the layer can skip intermediate frames. Readback
is outside the draw stack and never samples network video or another view.

A correct timestamp only after readback does not validate the pixels just
read. A successful marker readback needs the same tag before and after, the
generated quadrant marker for that PTS and generation, and the exact same
current target/intent. Reveal still requires the real matching codec
callback, the current Rust receipt and the same tag again during the UI
commit. A missing callback is not accepted. No compressed queue,
generation, or codec/Rust presentation deadlines were loosened. After two
verified generations the test stops and reports success only after retirement.

The single HPOfflineQA failure line retains its existing evidence bits, which
can combine observations from different samples in the current codec binding.
It can also include surfaceTrace, a bitmask of observations for that binding,
and lastFrameEvidence, using only evidence bits 4 to 128 for the last
successfully released sample. For example, 116 means the exact tag and
marker were consumed on that sample but no matching codec callback arrived.
These fields record categories, not timestamp values or pixels.

| Bit | Observation |
|---:|---|
| 1 | A real tagged release scheduled Main to check. |
| 2 | TextureView notified Main of an update. |
| 4 | Main accepted a matching real codec receipt. |
| 8 | Main requested the offline readback. |
| 16 | Readback unavailable. |
| 32 / 64 / 128 / 256 | At least one observed tag was zero / older / exact / newer. |
| 512 | Timestamp advanced during a copy; this sample is not stable proof. |
| 1024 | Stable exact-tag pixels failed the generated marker check. |
| 2048 | An older sample expired before a fresh one was reserved. |
| 4096 | This codec reported a callback for another or expired sample; not used. |
| 8192 | The Rust receipt gate did not accept the callback. |

An exact tag and verified marker can be observed before a codec callback; these
observations alone do not reveal or report PASS. A pass still requires
generation=2 after real codec and session retirement. Neither CI nor this
spare-phone test verifies Mac interoperability, remote input, Pad/HDMI or
4K performance.
