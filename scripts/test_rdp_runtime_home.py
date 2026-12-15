"""Host-side contract for the Android WinPR HOME bootstrap, using only fixture env."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class RdpRuntimeHomeTest(unittest.TestCase):
    def test_no_home_empty_home_and_existing_home_are_isolated(self):
        root = Path(__file__).resolve().parent.parent
        source = root / "native" / "rdp" / "test_runtime_home.c"
        with tempfile.TemporaryDirectory(prefix="evnc-rdp-home-test-") as folder:
            binary = Path(folder) / "runtime-home-test"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-pthread",
                            str(source), "-o", str(binary)], check=True, timeout=15)
            for mode, initial in (("parallel", None), ("empty", ""), ("existing", "/fixture-existing-home")):
                with self.subTest(mode=mode):
                    env = dict(os.environ, XDG_CONFIG_HOME="/fixture-config", TMPDIR="/fixture-temp")
                    if initial is None:
                        env.pop("HOME", None)
                    else:
                        env["HOME"] = initial
                    result = subprocess.run([str(binary), mode], env=env, check=True, stdout=subprocess.PIPE,
                                            text=True, timeout=5)
                    self.assertIn("unrelated environment untouched", result.stdout)


if __name__ == "__main__":
    unittest.main()
