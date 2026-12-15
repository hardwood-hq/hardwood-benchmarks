import json
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path

import nightly


class IndexTest(unittest.TestCase):
    def machines(self, root, listed, held):
        for name in held:
            (root / name).mkdir()
            (root / name / "history.json").write_text("{}")
        if listed is not None:
            (root / "machines.json").write_text(json.dumps(listed))
        nightly.index(Namespace(checkout=str(root)))
        return json.loads((root / "machines.json").read_text())

    def test_the_listed_order_is_kept_and_a_new_machine_follows_by_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.machines(Path(tmp), ["ryzen", "n300"], ["n300", "ryzen", "b", "a"]),
                             ["ryzen", "n300", "a", "b"])

    def test_a_listed_machine_without_a_history_is_dropped(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.machines(Path(tmp), ["gone", "ryzen", "n300"], ["n300", "ryzen"]),
                             ["ryzen", "n300"])

    def test_without_a_list_the_machines_are_ordered_by_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.machines(Path(tmp), None, ["ryzen", "n300"]), ["n300", "ryzen"])


if __name__ == "__main__":
    unittest.main()
