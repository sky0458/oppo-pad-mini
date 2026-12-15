"""Regression for the WinPR VM initialization entry point in the packaged bridge."""
import runpy
import unittest
from pathlib import Path
from unittest.mock import patch

VERIFIER = runpy.run_path(str(Path(__file__).with_name("verify-rdp-apk.py")))


class RdpJniExportsTest(unittest.TestCase):
    def verify_arm64(self, names, hidden=()):
        header = ("Machine: AArch64\nType: DYN (Shared object file)\n"
                  "LOAD 0x000000 0x000000 0x000000 0x000001 0x000001 R 0x4000\n"
                  "(SONAME) Library soname: [libevnc_rdp.so]\n"
                  "(NEEDED) Shared library: [libc.so]\n")
        symbols = "\n".join(
            f"{i}: 00000000000000a0 8 FUNC GLOBAL {'HIDDEN' if name in hidden else 'DEFAULT'} 10 {name}"
            for i, name in enumerate(sorted(names), 1)
        )
        verify = VERIFIER["verify_elf"]
        with patch.dict(verify.__globals__, {"inspect": lambda *_: header + symbols}):
            verify("llvm-readelf", Path("synthetic"), "arm64-v8a")

    def test_old_exports_without_android_lifecycle_fail(self):
        with self.assertRaisesRegex(ValueError, "JNI_OnLoad"):
            self.verify_arm64(VERIFIER["JNI"])

    def test_exact_lifecycle_and_bridge_methods_pass_without_other_exports(self):
        exact = VERIFIER["JNI"] | VERIFIER["JNI_LIFECYCLE"]
        self.verify_arm64(exact)
        with self.assertRaisesRegex(ValueError, "freerdp_context_new"):
            self.verify_arm64(exact | {"freerdp_context_new"})

    def test_a_hidden_loader_is_not_callable_by_art(self):
        with self.assertRaisesRegex(ValueError, "JNI_OnLoad.*not a visible JNI function"):
            self.verify_arm64(VERIFIER["JNI"] | VERIFIER["JNI_LIFECYCLE"], {"JNI_OnLoad"})


if __name__ == "__main__":
    unittest.main()
