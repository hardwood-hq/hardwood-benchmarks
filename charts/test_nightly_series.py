import json
import tempfile
import types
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


class UnstableIssueTest(unittest.TestCase):
    def issue(self, *verdicts):
        change = {"benchmark": "ScanBenchmark", "contender": "a", "commit": "b" * 40, "before_commit": "a" * 40,
                  "file": "series/m/Scan/a@e.csv", "verdicts": list(verdicts), "forks_ms": ["15.1;16.2;14.9"] * len(verdicts)}
        return nightly.unstable_issue(change, "https://results/", "box")

    def test_a_bimodal_contender_is_called_bimodal(self):
        title, body = self.issue("bimodal", "bimodal", "bimodal")
        self.assertEqual(title, "Scan.a: bimodal for 3 nights")
        self.assertIn("| 1 | bimodal | 15.1, 16.2, 14.9 |", body)
        self.assertIn(nightly.EXPLANATIONS["bimodal"], body)
        self.assertNotIn(nightly.EXPLANATIONS["not settled"], body)

    def test_a_contender_still_warming_up_is_called_not_settled(self):
        title, body = self.issue("not settled", "not settled", "not settled")
        self.assertEqual(title, "Scan.a: not settled for 3 nights")
        self.assertIn(nightly.EXPLANATIONS["not settled"], body)
        self.assertNotIn(nightly.EXPLANATIONS["bimodal"], body)

    def test_nights_of_both_verdicts_are_called_unstable_and_explain_both(self):
        title, body = self.issue("bimodal", "not settled", "bimodal")
        self.assertEqual(title, "Scan.a: unstable for 3 nights")
        for explanation in nightly.EXPLANATIONS.values():
            self.assertIn(explanation, body)

    def test_an_entry_recorded_without_its_forks_gets_an_issue_without_the_table(self):
        change = {"benchmark": "ScanBenchmark", "contender": "a", "commit": "b" * 40, "before_commit": "",
                  "file": "series/m/Scan/a@e.csv", "verdicts": ["bimodal"] * 3}
        title, body = nightly.unstable_issue(change, "https://results/", "box")
        self.assertEqual(title, "Scan.a: bimodal for 3 nights")
        self.assertNotIn("| Night |", body)


class UnstableSeriesTest(unittest.TestCase):
    """From a series' rows to what the issue and the page are made of."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        series = self.root / "series/m/ScanBenchmark"
        series.mkdir(parents=True)
        (series / "a@e.csv").write_text("commit,version,run,verdict,wall_forks_ms\nc1,v1,r1,,15.0;15.1;14.9\n")
        (series / "a@e.unsettled.csv").write_text(
            "commit,version,run,verdict,wall_forks_ms\n"
            + "".join("c{0},v{0},r{0},bimodal,15.{0};16.2;14.9\n".format(i) for i in (2, 3, 4)))
        (self.root / "nights.csv").write_text(
            "date,version,commit,run\n" + "".join("2026-01-0{0},v{0},c{0},r{0}\n".format(i) for i in (1, 2, 3, 4)))
        self.args = types.SimpleNamespace(results=str(self.root), hardwood=None)

    def test_an_unstable_series_is_recorded_with_its_verdicts_and_forks(self):
        changes = []
        nightly.unstable(self.args, "series/m/", "r4", {"r1", "r2", "r3", "r4"}, changes, "2026-01-04")
        self.assertEqual(len(changes), 1)
        self.assertEqual(changes[0]["verdicts"], ["bimodal"] * 3)
        self.assertEqual(changes[0]["forks_ms"], ["15.2;16.2;14.9", "15.3;16.2;14.9", "15.4;16.2;14.9"])
        title, body = nightly.unstable_issue(changes[0], "https://results/", "box")
        self.assertEqual(title, "Scan.a: bimodal for 3 nights")
        self.assertIn("| 3 | bimodal | 15.4, 16.2, 14.9 |", body)

    def test_the_page_names_the_verdict_of_an_unstable_series(self):
        nightly.page(self.args)
        (series,) = json.loads((self.root / "history.json").read_text())["series"]
        self.assertEqual((series["unstable"], series["instability"]), (3, "bimodal"))


if __name__ == "__main__":
    unittest.main()
