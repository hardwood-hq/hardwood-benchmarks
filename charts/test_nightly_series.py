import tempfile
import unittest
from pathlib import Path

import nightly


class SeriesFilesTest(unittest.TestCase):
    def test_a_series_with_only_unsettled_rows_is_listed_beside_settled_ones(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ("Scan/a@e.csv", "Scan/b@e.unsettled.csv", "Scan/c@e.csv", "Scan/c@e.unsettled.csv"):
                path = root / "series/m" / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("commit\nA\n")
            self.assertEqual(nightly.series_files(tmp), [
                ("series/m/Scan/a@e.csv", None),
                (None, "series/m/Scan/b@e.unsettled.csv"),
                ("series/m/Scan/c@e.csv", "series/m/Scan/c@e.unsettled.csv"),
            ])


if __name__ == "__main__":
    unittest.main()
