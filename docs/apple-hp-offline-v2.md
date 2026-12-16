# Offline Apple HP Android verification, v2

The independent validation application ID is io.github.externalvnc.applehp.lab.v2.
It does not replace v1 or the ordinary VNC/RDP app. It has no network
entry or permission, does not connect to a Mac, and measures neither Apple
HP interoperability nor 4K/HDMI performance.

The v1 64×64 fixture was below the minimum declared by some actual hardware
AVC decoders. This build uses a dedicated, generated 1280×720 progressive,
8-bit 4:2:0 Constrained Baseline Level 3.1 clip at 30 fps, not higher
reported dimensions on the old stream. Hardware-only codec selection and
the exact size/rate gate remain mandatory. The original 64×64 fixture in
the other diagnostic app is unchanged.

## Source and proof

- app/src/appleHpLab/res/raw/hp_offline_720p_v2.mp4, 43,542 bytes, SHA-256
  579453d68a801c586ecb6e8b789cb4db98a938dc8b8be4ed112a0af0450dba42.
- Generated locally from math-only color quadrants with
  python3 scripts/generate-apple-hp-lab-fixture.py, FFmpeg 7.1.6 and libx264.
  No screen content, sensor, network media, or user data is used.
- 24 samples, an exact 1 MHz MP4 timebase, sync samples 0 and 12 (0 and
  400,000 µs), no B frames. Expected PTS is (index × 1,000,000 + 15) / 30
  with integer division. Actual sample times and both independent starts
  are checked by MediaExtractor before admission. Every decoded marker of
  the asset was additionally checked with FFmpeg on Linux. That is not an
  Android hardware result.
- First GOP markers always have bit 3 clear, second GOP markers always have
  it set. An old-GOP image cannot count as passing the next hardware Surface.
  An actual output serial, current receipt, live SurfaceTexture timestamp and
  generated marker must agree before revealing. The proof stops rather than
  treating a dropped callback as success. After the second verified frame the
  test stops feeding, and emits a pass only after the codec and local owner
  retire.

HPOfflineQA emits one failure record or a two-generation pass per explicit
button run. It includes a stable stage/code, local generation, elapsed
milliseconds, fixed SDK/capability counters, platform error class and
numeric codec/native result when available. Evidence bits report only which
steps were reached (output format/buffer, release, render receipt, texture
timestamp, local marker and reveal), never client identifiers, pixels,
compressed media, credentials or exception strings. On Android versions
where render callbacks can be late or omitted, a timeout is not a pass.
The TextureView callback only queues a later Main evaluation; it does not
read back a bitmap from inside the draw stack.

GitHub Actions runs the same manifest/offline, APK signature, identity and
four-ABI 16 KiB ELF/ZIP packaging gates. No test APK is publicly uploaded.
