# Third-party notices for the opt-in Android RDP client

The RDP native library links selected FreeRDP/WinPR and OpenSSL components.
The upstream sources are compiled without source modifications. The app's JNI
adapter and the Android build configuration are separate project sources.

| Component | Upstream source | License |
| --- | --- | --- |
| FreeRDP and WinPR 3.34.2 | [f7bb5b712d625c4213db35ec2b3d2688cf971ff7](https://github.com/FreeRDP/FreeRDP/tree/f7bb5b712d625c4213db35ec2b3d2688cf971ff7) | Apache License 2.0 |
| Android NDK CPU features embedded by WinPR | [upstream notice](https://github.com/FreeRDP/FreeRDP/blob/f7bb5b712d625c4213db35ec2b3d2688cf971ff7/winpr/libwinpr/sysinfo/cpufeatures/NOTICE) (Copyright © 2010, 2016 The Android Open Source Project) | BSD 2-Clause (sources); upstream component notice under Apache License 2.0 |
| OpenSSL 3.5.10 | [938b2b47eb2a7c2d12fd0f23aa14b560249883ca](https://github.com/openssl/openssl/tree/938b2b47eb2a7c2d12fd0f23aa14b560249883ca) | Apache License 2.0 |

The full upstream license files are distributed alongside this notice.
Upstream source trees retain their per-file copyright and modification
notices. OpenSSL's dual-licensed directory and proxy-certificate code is
used under its Apache 2.0 terms; these files also credit Richard Levitte
and the Royal Institute of Technology, Stockholm. The upstream Android user interface and its MPL-licensed JNI adapter
are not used or distributed. Optional multimedia libraries, virtual channels,
and server components are disabled in this build configuration.
