# V4 maintenance: offline two-stage Surface verification

The validation application ID stays **io.github.externalvnc.applehp.lab.v4**.
It has no network permission, no remote input or Apple sign-in, and uses the
same repository-made AVC 1280×720@30 clip. This maintenance branch starts at
V4 (`a7113eac33a70570631dbed6d982e7c48c0919d3`) and carries the local proof
fix from `f476fbcb9ec6862877a742077b1406bf5f640790`; that experimental
commit and the original V4 are unchanged. The displayed version name is
`0.21.0-apple-hp-lab-v4`; the lab-only code is 44 so it can replace the
same-signed code 42. The production variant is unchanged.

The maintenance workflow explicitly builds an unsigned validation input,
checks its APK identity, 16 KiB ZIP/ELF alignment, four ABIs, JNI exports and
absence of a signer, and uploads nothing. For a private rebuild use
`gradle --no-daemon -PappleHpLab=true -PappleHpLabUnsigned=true :app:assembleAppleHpLab`
on the verified clean commit with the workflow's pinned tools. The unsigned
output is not installable. An approved installation must use the existing
V4 signer, preserve app data and verify the installed version and certificate.
Never substitute a signer, uninstall the app or bypass Android's signature gate.

## Device evidence addressed

On the API 29 diagnostic device V4 twice reached real hardware format/output,
real release, actual matching SurfaceTexture tag and correct generated pixels,
but did not get an accepted callback while that frame was current. The runs
counted 10 and 9 different nonzero original PTS matches for their own already
consumed frame, within 900 ms of pre-submit, after precisely one later real
Surface release. Zero-/two-or-more-successor joint counts, namespace/unit
lookalikes, unknown values and the two ledger overflows were all zero. Thus
this change targets a narrow callback-ordering incompatibility; the Android
10 buffer-reuse implementation is a plausible explanation, not an observed
vendor GraphicBuffer-handle trace. See [V4 evidence](apple-hp-offline-v4.md).

## Two-stage proof backported to V4

* A Rust-guarded releaseOutputBuffer invokes real MediaCodec. The local
  source alone receives the exact Rust release ticket. That ticket identifies
  a particular decoder reference, binding, source generation and original PTS;
  a positive monotonic tag separately identifies the actual Surface position.
* With the cover up, Main performs actual TextureView readback outside draw,
  bracketed by the same tag before and after, and verifies the generated
  marker for **that** PTS and generation. If A already has its own exact
  real MediaCodec callback, only A may be revealed. Otherwise the codec worker
  may release one real B after A's own marker was seen, inside A's existing
  expiry. Both Java and Rust refuse B once A has an accepted callback.
* An exact real MediaCodec callback for A may arrive after B. Only the
  original A PTS on that codec/binding and A's release ticket earn A's Rust
  render receipt. B's release is **not** a callback for B. If B is still
  current, it must separately have its own real Rust release, current exact
  tag and independently matching generated pixels; A's marker never counts
  for B. The native transition checks the two records and the latest actual
  release. It only seals if the short Main callback rechecks its target,
  intent/tag and actually opens the cover. This cannot be used by an
  authorized remote Source.
* The native 150 ms compressed queue and 1 s receipt stay unchanged. The
  Java pair deadline starts before A's accepted codec submission and is
  capped at 900 ms; B cannot extend it. No third Surface release, guessed
  PTS transformation, stale generation, waiting lock on Main, or hidden
  permissive fallback. No software decoder is accepted. If the independent
  A/B facts cannot be obtained in time, the result still fails.

A terminal pass is for two separate actual codec/Surface generations and
safe retirement. It records g1Ack=A, g1Visible=A or B, g2Ack=A and
g2Visible=A or B, plus the count of generations using a successor. These
fields do not say A and B were the same frame or that the visible B had a
callback. The actual Java state-holder and Rust FFI host regressions are
in addition to the earlier design model. They do not stand in for a device
result. This tests neither Apple session setup nor input, Pad/HDMI, or
performance.
