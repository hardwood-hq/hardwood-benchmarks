import csv
import json
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace

import nightly


class NightlyBaselineTest(unittest.TestCase):
    def test_report_compares_only_with_earlier_settled_nights(self):
        with tempfile.TemporaryDirectory() as tmp:
            results = Path(tmp)
            # The series in commit order, as it stood on Nov 24: three backfills of older commits
            # ran on Nov 22 after that night's run, and the Nov 22 and 23 nights measured the
            # same commit. The last three rows are the nights.
            series = [("2026-10-11T16:02:59Z", "beta2", "2026-11-22T05:10:37+0100", 2080),
                      ("2026-11-10T10:07:46+01:00", "4e51455", "2026-11-22T03:48:37+0100", 1400),
                      ("2026-11-11T10:21:26+01:00", "5f5b27b", "2026-11-22T04:29:59+0100", 1420),
                      ("2026-11-21T21:14:02+01:00", "5c42836", "2026-11-22T03:01:28+0100", 1156.67),
                      ("2026-11-21T21:14:02+01:00", "5c42836", "2026-11-23T03:00:31+0100", 1170),
                      ("2026-11-23T22:44:40+01:00", "25e397d", "2026-11-24T03:01:28+0100", 1170)]
            rows = [dict(time=time, commit=commit, version="v", run=run, cpu_ms=cpu,
                         wall_ms=1, alloc_bytes=1, live_bytes="")
                    for time, commit, run, cpu in series]
            with (results / "series.csv").open("w", newline="") as f:
                writer = csv.DictWriter(f, rows[0])
                writer.writeheader()
                writer.writerows(rows)
            with (results / "nights.csv").open("w", newline="") as f:
                writer = csv.DictWriter(f, ["date", "run"])
                writer.writeheader()
                # Newest first, so that the report has to order the nights itself.
                writer.writerows(dict(date=r["run"][:10], run=r["run"]) for r in reversed(rows[3:]))
            contender = dict(benchmark="FlatScan", contender="row", file="series.csv", verdict="")
            for row, expected in zip(rows[3:], ["", "+1.2 %", "+0.6 %"]):
                summary = dict(row, machine="m", contenders=[contender])
                path = results / "summary.json"
                path.write_text(json.dumps(summary))
                nightly.report(SimpleNamespace(results=tmp, summary=path, date=row["run"][:10],
                                              status=None, out=None))
                report = (results / "reports/latest.md").read_text().splitlines()
                line = next(line for line in report if line.startswith("| FlatScan |"))
                self.assertEqual(line.split("|")[6].strip(), expected)

    def test_latest_settled_value_per_night_and_five_night_limit(self):
        # One rerun on the 22nd, a missing observation on the 24th, six usable nights.
        samples = [(20, 500), (21, 100), (22, 25), (22, 100), (23, 80),
                   (24, ""), (25, 60), (26, 70)]
        prior = [dict(run=f"2026-11-{day}T{i:02}:00:00+0100", cpu_ms=value)
                 for i, (day, value) in enumerate(samples)]
        self.assertEqual(nightly.against_last(prior, {"cpu_ms": 100}, "cpu_ms"), "+25.0 %")
