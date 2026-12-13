import collections
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("diagnostic", Path(__file__).with_name("diagnose-vulkan-foundation.py"))
diag = importlib.util.module_from_spec(spec)
spec.loader.exec_module(diag)


class DiagnosticPlanTest(unittest.TestCase):
    def test_exact_partition_preserves_all_138_comparisons(self):
        expected = {"hot": 21, "mixed": 26, "match": 13, "conflict": 36,
                    "dense": 16, "dct-short": 13, "dct-long": 13}
        full = diag.selected_plan()
        self.assertEqual(collections.Counter(row[2] for row in full), expected)
        self.assertEqual(len(full), len(set(full)))
        partition = [row for scene in diag.ALL_SCENES for row in diag.selected_plan(scene)]
        self.assertCountEqual(full, partition)
        self.assertEqual(diag.gate.PAIRS, 20)
        self.assertEqual(diag.gate.AA_PAIRS, 10)

    def test_only_references_for_the_selected_shard_are_built(self):
        all_revisions = diag.revision_map("f" * 40)
        for scene in diag.ALL_SCENES:
            plan = diag.selected_plan(scene)
            needed = diag.required_revisions(plan)
            self.assertIn("candidate", needed)
            self.assertTrue(needed < set(all_revisions))
            self.assertTrue(all(row[2] == scene for row in plan))
            self.assertTrue(all(before in needed and after in needed for before, after, *_ in plan))


if __name__ == "__main__":
    unittest.main()
