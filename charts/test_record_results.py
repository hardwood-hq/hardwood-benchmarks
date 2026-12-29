import importlib.util
import tempfile
import unittest
from pathlib import Path

_spec = importlib.util.spec_from_file_location("record_results", Path(__file__).resolve().parent / "record-results.py")
record_results = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(record_results)


class AddRowTest(unittest.TestCase):
    def test_a_series_with_a_column_this_version_does_not_know_keeps_its_rows(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "a.csv"
            path.write_text("time,commit,run,later\n2026-12-01T00:00:00Z,A,1,x\n")
            before = path.read_bytes()
            with self.assertRaises(ValueError):
                record_results.add_row(str(path), {"time": "2026-12-02T00:00:00Z", "commit": "B", "run": "2"})
            self.assertEqual(path.read_bytes(), before)


if __name__ == "__main__":
    unittest.main()
