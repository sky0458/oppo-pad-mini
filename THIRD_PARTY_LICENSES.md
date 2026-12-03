# Third-Party Licenses and Open-Source Notices

`oppo-pad-mini` is licensed under the [MIT License](LICENSE). Under MPL 2.0 §3.3 ("Distribution of a Larger Work"), individual files adapted from MPL 2.0-covered sources remain governed by the Mozilla Public License, Version 2.0, while independent files in this repository remain under MIT.

## 1. MPL 2.0 Covered Files

### noVNC-ARD
- **Upstream repository:** https://github.com/peetinc/noVNC-ARD
- **Pinned reference commit:** `d699293635083c9e0c30c8f9480993865653772a` (`Version noVNC-ARD as 1.1.2+1.6.0`, 2026-10-15)
- **License:** Mozilla Public License Version 2.0 ([LICENSES/MPL-2.0.txt](LICENSES/MPL-2.0.txt))
- **Upstream copyright:** Copyright (c) 2026 Peet, Inc.
- **Upstream reference files:**
  - `ard/decoders/zlib-thousands.js`
  - `ard/decoders/mvs.js`
  - `ard/decoders/mvs-bitstream.js`
  - `ard/decoders/mvs-tables.js`
  - `ard/decoders/mvs-rice.js`
  - `ard/decoders/mvs-huffman.js`
  - `ard/decoders/mvs-idct.js`
  - `ard/tests/test.mvs.js`
- **Covered production files in this repository (14 files):**
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/ArdThousandsDecoder.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/ArdMvsDecoder.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsBitStream.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsDecoderState.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsFullUpdateDecoder.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsHuffmanDecoder.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsIdct.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsPacketReader.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsPartialUpdateDecoder.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsQuantizationTables.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsRiceDecoder.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsTables.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsTileBaseline.java`
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsTileCache.java`
- **Covered test files containing migrated vectors / wire tests (6 files):**
  - `app/src/test/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsCoreComponentsTest.java`
  - `app/src/test/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsFullUpdateAndCacheTest.java`
  - `app/src/test/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsPartialUpdateTest.java`
  - `app/src/test/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsCrossValidationAndLifecycleTest.java`
  - `app/src/test/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsFuzzTest.java`
  - `app/src/test/java/io/github/externalvnc/repo/manager/rfb/MvsProtocolIntegrationTest.java`
- **Notes:** Every covered file retains the MPL 2.0 Exhibit A license header, Peet, Inc. copyright notice, and pinned commit reference, and remains available in Source Code Form under MPL 2.0.

## 2. Independent Standard Implementations (MIT)

- **RFB / ZRLE (`ZrleDecoder.java`):** Implemented independently in pure Java directly from [RFC 6143 §7.7.6](https://datatracker.ietf.org/doc/html/rfc6143#section-7.7.6) without copying third-party decoder source code. Licensed under MIT as part of `oppo-pad-mini`.
- **Generic Codec Framework & Session Layer:** `DecodeEffect.java`, `DecodeResult.java`, `EncodingRegistry.java`, `FramebufferState.java`, `FrameCoverage.java`, `ZlibChunkedReader.java`, `EncodingPolicy.java`, `EncodingFallbackState.java`, `MvsStats.java`, `SessionMetrics.java`, `ViewerActivity.java` and benchmark harnesses are original MIT-licensed code.

## 3. Gradle Runtime and Test Dependencies

| Dependency | Version | License |
| --- | --- | --- |
| `com.google.android.material:material` | 1.12.0 | Apache-2.0 |
| `androidx.recyclerview:recyclerview` | 1.3.2 | Apache-2.0 |
| `junit:junit` (test only) | 4.13.2 | EPL-1.0 |
| `org.robolectric:robolectric` (test only) | 4.14.1 | MIT |
