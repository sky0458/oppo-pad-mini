# Third-Party Licenses and Open-Source Notices

`oppo-pad-mini` is licensed under the [MIT License](LICENSE). Under MPL 2.0 §3.3 ("Distribution of a Larger Work"), individual files adapted from MPL 2.0-covered sources remain governed by the Mozilla Public License, Version 2.0, while independent files in this repository remain under MIT.

## 1. MPL 2.0 Covered Files

### noVNC-ARD
- **Upstream repository:** https://github.com/peetinc/noVNC-ARD
- **Pinned reference commit:** `d699293635083c9e0c30c8f9480993865653772a` (`Version noVNC-ARD as 1.1.2+1.6.0`, 2026-10-15)
- **License:** Mozilla Public License Version 2.0 ([LICENSES/MPL-2.0.txt](LICENSES/MPL-2.0.txt))
- **Upstream copyright:** Copyright (c) 2026 Peet, Inc.
- **Upstream reference file:** `ard/decoders/zlib-thousands.js`
- **Covered file in this repository:**
  - `app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/ArdThousandsDecoder.java`
- **Notes:** The covered file retains the MPL 2.0 Exhibit A license notice and remains available in Source Code Form under MPL 2.0.

## 2. Independent Standard Implementations (MIT)

- **RFB / ZRLE (`ZrleDecoder.java`):** Implemented independently in pure Java directly from [RFC 6143 §7.7.6](https://datatracker.ietf.org/doc/html/rfc6143#section-7.7.6) without copying third-party decoder source code. Licensed under MIT as part of `oppo-pad-mini`.

## 3. Gradle Runtime and Test Dependencies

| Dependency | Version | License |
| --- | --- | --- |
| `com.google.android.material:material` | 1.12.0 | Apache-2.0 |
| `androidx.recyclerview:recyclerview` | 1.3.2 | Apache-2.0 |
| `junit:junit` (test only) | 4.13.2 | EPL-1.0 |
| `org.robolectric:robolectric` (test only) | 4.14.1 | MIT |
