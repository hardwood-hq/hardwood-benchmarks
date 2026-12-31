import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import nightly


def point(commit, before=10, after=20, metric="wall_ms"):
    return commit, [{"metric": metric, "mean_before": before, "mean_after": after, "pvalue": 0.001}]


class ReanalysisTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.series = self.root / "series/m/Scan/row@e.csv"
        self.series.parent.mkdir(parents=True)
        (self.root / "otava.yaml").write_text('tests:\n  "scan":\n    file: "series/m/Scan/row@e.csv"\n')
        self.args = SimpleNamespace(results=tmp.name, date="2026-11-21", summary=None, plan=None)

    def analyze(self, commits, points):
        self.series.write_text("commit,version\n" + "".join(f"{c},v{c}\n" for c in commits))
        with patch.object(nightly, "otava", return_value={"scan": dict(points)}):
            nightly.analyze(self.args)
        return json.loads((self.root / "changes.json").read_text())

    def test_backfill_revises_known_interval_and_keeps_alert_identity(self):
        (self.root / "nights.csv").write_text("date,run,commit\n2026-11-21,2026-11-21T03:00:00Z,C\n")
        old, = self.analyze("AC", [point("C")])
        self.assertEqual(old["status"], "regression")
        old.update(issue="https://example.org/1", side_by_side={"metrics": {}})
        nightly.save(self.root / "changes.json", [old])
        self.args.date = "2026-11-22"
        revised, = self.analyze("ABC", [point("B", 12, 18)])
        self.assertEqual((revised["before_commit"], revised["commit"]), ("A", "B"))
        self.assertEqual(revised["metrics"]["wall_ms"]["percent"], 50)
        for key in ("id", "issue", "found"):
            self.assertEqual(revised[key], old[key])
        # Only a backfill measured B, but the step already has an issue.
        self.assertEqual(revised["status"], "regression")
        self.assertNotIn("side_by_side", revised)
        self.assertEqual(self.analyze("ABC", [point("B", 12, 18)]), [revised])

    def test_withdrawn_finding_returns_inside_original_interval(self):
        old, = self.analyze("AD", [point("D")])
        old["issue"] = "https://example.org/1"
        nightly.save(self.root / "changes.json", [old])
        self.analyze("ABD", [])
        self.args.date = "2026-11-23"
        restored, = self.analyze("ABCD", [point("B")])
        self.assertEqual(restored["commit"], "B")
        for key in ("id", "found", "issue"):
            self.assertEqual(restored[key], old[key])

    def test_same_regression_keeps_its_issue_when_the_flagged_metric_changes(self):
        (self.root / "nights.csv").write_text("date,run,commit\n2026-11-21,2026-11-21T03:00:00Z,B\n")
        old, = self.analyze("AB", [point("B", 100, 103.06)])
        old["issue"] = "https://example.org/1"
        nightly.save(self.root / "changes.json", [old])

        self.args.date = "2026-11-22"
        changes = self.analyze("ABB", [point("B", 100, 101.09, "alloc_bytes")])
        self.assertEqual(len(changes), 1)
        revised = changes[0]
        for key in ("id", "found", "issue", "before_commit", "commit"):
            self.assertEqual(revised[key], old[key])
        self.assertEqual(revised["status"], "regression")
        self.assertEqual(list(revised["metrics"]), ["alloc_bytes"])

    def test_split_follows_the_metrics_that_originally_moved(self):
        def improvement(commit, wall_drop, allocation_drop=None):
            commit, metrics = point(commit, 100, 100 - wall_drop)
            if allocation_drop is not None:
                metrics.append(dict(metrics[0], metric="alloc_bytes", mean_after=100 - allocation_drop))
            return commit, metrics

        old, = self.analyze("AE", [improvement("E", 16, 53)])
        changes = self.analyze("ABCDE", [improvement("D", 4), improvement("B", 12, 53)])
        self.assertEqual(len(changes), 2)
        self.assertEqual(next(c["commit"] for c in changes if c["id"] == old["id"]), "B")

    def test_duplicate_legacy_ids_are_repaired_once(self):
        points = [point("B"), point("C", 20, 10), point("D")]
        changes = self.analyze("ABCD", points)
        for change, identity in zip(changes, ["legacy", "legacy", "legacy@2"]):
            change["id"] = identity
        changes[1]["issue"] = ""
        nightly.save(self.root / "changes.json", changes)
        repaired = self.analyze("ABCD", points)
        self.assertEqual(len({c["id"] for c in repaired}), 3)
        self.assertEqual(repaired[0]["id"], "legacy")
        self.assertEqual(repaired[2]["id"], "legacy@2")
        self.assertEqual(repaired[1]["issue"], "")
        self.assertEqual(self.analyze("ABCD", points), repaired)

    def test_adjacent_points_and_retraction(self):
        old, = self.analyze("ABC", [point("C")])
        changes = self.analyze("ABC", [point("B"), point("C")])
        self.assertEqual(len(changes), 2)
        self.assertEqual(next(c["id"] for c in changes if c["commit"] == "C"), old["id"])
        self.args.date = "2026-11-22"
        changes = self.analyze("ABC", [])
        self.assertEqual([c["status"] for c in changes], ["superseded"] * 2)
        nightly.page(SimpleNamespace(results=self.root, hardwood=None))
        self.assertEqual(json.loads((self.root / "history.json").read_text())["changes"], [])
        restored = self.analyze("ABC", [point("C")])
        active, = [c for c in restored if c["status"] != "superseded"]
        self.assertEqual(active["id"], old["id"])

    def test_incomplete_metric_batch_preserves_findings(self):
        self.analyze("AC", [point("C")])
        state = (self.root / "changes.json").read_bytes()

        def otava_output(argv, **kwargs):
            metric = argv[argv.index("--metrics") + 1]
            output = "" if metric == "cpu_ms" else '{"scan": []}'
            return subprocess.CompletedProcess(argv, 0, stdout=output, stderr="")

        with patch.object(subprocess, "run", side_effect=otava_output):
            with self.assertRaisesRegex(SystemExit, "cpu_ms.*scan"):
                nightly.analyze(self.args)
        self.assertEqual((self.root / "changes.json").read_bytes(), state)

    def test_the_cpu_time_of_the_s3_reads_has_a_larger_minimum_change(self):
        asked = []

        def otava_output(argv, **kwargs):
            metric = argv[argv.index("--metrics") + 1]
            names = argv[argv.index("--since") + 2:]
            smallest = float(argv[argv.index("--magnitude") + 1])
            asked.extend((name, metric, smallest) for name in names)
            return subprocess.CompletedProcess(argv, 0, stdout=json.dumps({n: [] for n in names}), stderr="")

        with patch.object(subprocess, "run", side_effect=otava_output):
            nightly.otava(self.args.results, {"scan": "series/m/Scan/row@e.csv",
                                              "s3": "series/m/S3ScanBenchmark/read@e.csv"})
        self.assertCountEqual(asked, [
            ("scan", "wall_ms", 0.03), ("scan", "cpu_ms", 0.05), ("scan", "alloc_bytes", 0.01),
            ("s3", "wall_ms", 0.03), ("s3", "cpu_ms", 0.25), ("s3", "alloc_bytes", 0.01)])
