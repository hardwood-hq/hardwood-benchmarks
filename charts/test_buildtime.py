import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

import buildtime
import nightly
import settling

CHECKOUT = Path(__file__).resolve().parent.parent
_spec = importlib.util.spec_from_file_location("record_results", CHECKOUT / "charts/record-results.py")
record_results = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(record_results)

# Stands in for Maven: logs test runs, one class in two of them, leaves build output and the tests' clone, and logs whether the
# tree was clean and the clone there when it started.
MVNW = """#!/usr/bin/env bash
echo "output:$([ -e core/target/output ] && echo left || echo none)" \
     "clone:$([ -e parquet-testing-runner/target/parquet-testing/data ] && echo kept || echo none)" >> "$BUILDS_SEEN"
echo "$*" >> "$BUILDS_SEEN"
[ -z "${BUILD_FAILS:-}" ] || { echo "[ERROR] a test failed"; echo "[ERROR] BUILD FAILURE"; exit 1; }
mkdir -p core/target parquet-testing-runner/target/parquet-testing
touch core/target/output parquet-testing-runner/target/parquet-testing/data
git init -q parquet-testing-runner/target/parquet-testing
echo "[INFO] Tests run: 30, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.1 s -- in dev.hardwood.ATest"
echo "[WARNING] Tests run: 30, Failures: 0, Errors: 0, Skipped: 1"
echo "[INFO] Tests run: 10, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.1 s -- in dev.hardwood.ATest"
echo "[INFO] Tests run: 10, Failures: 0, Errors: 0, Skipped: 0"
echo "[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0"
"""


class BuildRunTest(unittest.TestCase):
    """run-regression.sh with a clone whose Maven is a stand-in, up to the recorded series."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.seen = self.root / "seen"
        self.clone = self.root / "clone"
        self.clone.mkdir()
        (self.clone / "mvnw").write_text(MVNW)
        (self.clone / "mvnw").chmod(0o755)
        (self.clone / ".gitignore").write_text("target/\n")
        self.git("init", "-q")
        self.git("add", "mvnw", ".gitignore")
        self.git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-q", "-m", "A build")
        self.commit = self.git("rev-parse", "HEAD")
        self.version = "1.2.0-main{}-SNAPSHOT".format(self.commit[:7])
        # A checkout of its own: the run writes to target/.
        self.checkout = self.root / "benchmarks"
        self.checkout.mkdir()
        files = subprocess.run(["git", "ls-files", "-co", "--exclude-standard", "*.sh", "charts/*.py", "pom.xml"],
                               cwd=CHECKOUT, check=True, capture_output=True, text=True).stdout.split()
        for name in files:
            target = self.checkout / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((CHECKOUT / name).read_bytes())
            target.chmod((CHECKOUT / name).stat().st_mode)
        for argv in (["init", "-q"], ["add", "."], ["-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-q", "-m", "B"]):
            subprocess.run(["git", *argv], cwd=self.checkout, check=True)

    def git(self, *argv):
        return subprocess.run(["git", *argv], cwd=self.clone, check=True, capture_output=True, text=True).stdout.strip()

    def run_build(self, version, **env):
        return subprocess.run(["./run-regression.sh", "--profile", "nightly", "--only", "build", "--out", str(self.root / "out"), version],
                              cwd=self.checkout, capture_output=True, text=True,
                              env=dict(os.environ, HARDWOOD_CLONE=str(self.clone), BENCH_MACHINE_NAME="box",
                                       BUILDS_SEEN=str(self.seen), NIGHTLY_BUILDING=str(self.root / "building"), **env))

    def record(self):
        results = self.root / "results/box"
        results.mkdir(parents=True, exist_ok=True)
        subprocess.run(["python3", "charts/record-results.py", str(self.root / "out"), self.version, "--results", str(results),
                        "--hardwood-repo", str(self.clone), "--summary", str(self.root / "summary.json")],
                       cwd=self.checkout, check=True, capture_output=True, text=True)
        return results, json.loads((self.root / "summary.json").read_text())

    def test_a_build_is_timed_and_recorded_as_a_series(self):
        done = self.run_build(self.version)
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        # The unrecorded build fetches the tests' clone; every build starts without output.
        self.assertEqual(self.seen.read_text().splitlines()[::2], ["output:none clone:none"] + ["output:none clone:kept"] * 3)
        self.assertEqual(set(self.seen.read_text().splitlines()[1::2]), {"-B -ntp verify -DsplitCoreTests"})
        self.assertFalse((self.root / "building").exists())

        results, summary = self.record()
        contender, = summary["contenders"]
        self.assertEqual((contender["benchmark"], contender["contender"], contender["script"]), ("HardwoodBuild", "verify", "build"))
        settled = contender["file"] if not contender["verdict"] else contender["file"][:-4] + ".unsettled.csv"
        row, = nightly.rows_of(results / settled)
        self.assertEqual((row["commit"], row["tests"], row["alloc_bytes"]), (self.commit, "42", ""))
        self.assertEqual(len(row["wall_forks_ms"].split(";")), 3)
        self.assertGreater(float(row["cpu_ms"]), 0)
        nightly.report(Namespace(results=str(results), date="2026-12-29", summary=str(self.root / "summary.json"),
                                 out=str(self.root / "out"), status=None))
        self.assertIn("| HardwoodBuild | verify |", (results / "reports/latest.md").read_text())

    def test_a_failed_build_is_listed_and_writes_no_results(self):
        done = self.run_build(self.version, BUILD_FAILS="1")
        self.assertEqual(done.returncode, 1)
        log = self.checkout / "target/build-time/logs" / self.version / "warmup-1.log"
        self.assertEqual((self.root / "out/not-run.txt").read_text(),
                         "  {}  build: not recorded, the build failed with exit 1, see {}\n".format(self.version, log))
        self.assertEqual(list((self.root / "out").glob("**/bench-metrics-*")), [])
        self.assertFalse((self.root / "building").exists())

    def test_a_lock_a_killed_checkout_left_does_not_stop_the_next_run(self):
        self.assertEqual(self.run_build(self.version).returncode, 0)
        lock, = [p / "index.lock" for p in (self.clone / ".git/worktrees").iterdir()]
        lock.touch()
        done = self.run_build(self.version)
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)

    def test_a_build_step_that_dies_unexpectedly_is_listed(self):
        (self.checkout / "charts/buildtime.py").write_text(
            (self.checkout / "charts/buildtime.py").read_text().replace("    fetched, aside =", "    raise OSError('disk full')\n    fetched, aside ="))
        done = self.run_build(self.version)
        self.assertEqual(done.returncode, 1)
        log = self.root / "out" / self.version / "run-1/build.log"
        self.assertEqual((self.root / "out/not-run.txt").read_text(),
                         "  {}  build: not recorded, run-build.sh exited 1, see {}\n".format(self.version, log))

    def test_a_release_is_built_from_its_tag(self):
        self.git("tag", "v1.1.0.Final")
        done = self.run_build("1.1.0.Final")
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        meta = (self.root / "out/1.1.0.Final/run-1/bench-meta-HardwoodBuild.tsv").read_text()
        self.assertEqual(meta.splitlines()[0], "hardwood\t1.1.0.Final ({})".format(self.commit[:7]))

    def test_a_version_without_a_commit_is_refused(self):
        self.run_build("1.2.0-SNAPSHOT")
        self.assertEqual((self.root / "out/not-run.txt").read_text(),
                         "  1.2.0-SNAPSHOT  build: not recorded, 1.2.0-SNAPSHOT names no commit: it is neither a "
                         "release tag nor <version>-main<commit>-SNAPSHOT\n")


class ContainersTest(unittest.TestCase):
    def test_only_the_containers_the_build_left_are_removed(self):
        removed = []
        with patch.object(buildtime, "gone_within", side_effect=[False, True]), \
                patch.object(buildtime, "test_containers", return_value={"mine", "other"}), \
                patch.object(subprocess, "run", side_effect=lambda argv, **kwargs: removed.append(argv)):
            buildtime.end_containers({"other"})
        self.assertEqual(removed, [["podman", "rm", "--force", "--time", "0", "mine"]])


class BuildAnalysisTest(unittest.TestCase):
    def test_one_slow_build_does_not_make_a_run_bimodal(self):
        def forks(*scores):
            return {i: {"warmup": [], "measurement": s} for i, s in enumerate(scores)}
        self.assertIsNone(settling.verdict(forks([37.0], [37.2], [42.0])))
        self.assertEqual(settling.verdict(forks([37.0, 37.1], [37.2, 37.1], [42.0, 42.1])), "bimodal")

    def test_otava_is_asked_only_for_the_metrics_a_series_has(self):
        calls = {}

        def run(argv, **kwargs):
            metric, magnitude = argv[argv.index("--metrics") + 1], argv[argv.index("--magnitude") + 1]
            tests = argv[argv.index("--since") + 2:]
            calls[(metric, magnitude)] = tests
            return subprocess.CompletedProcess(argv, 0, stdout=json.dumps({t: [] for t in tests}), stderr="")

        with patch.object(subprocess, "run", side_effect=run):
            nightly.otava(".", {"scan": "series/m/Scan/row@e.csv", "build": "series/m/HardwoodBuild/verify@e.csv"})
        self.assertEqual(calls, {("wall_ms", "0.03"): ["scan"], ("cpu_ms", "0.05"): ["scan", "build"],
                                 ("alloc_bytes", "0.01"): ["scan"], ("wall_ms", "0.05"): ["build"]})

    def test_otava_yaml_names_the_metrics_of_a_build(self):
        with tempfile.TemporaryDirectory() as tmp:
            for cls in ("Scan", "HardwoodBuild"):
                path = Path(tmp) / "series/m" / cls / "c@e.csv"
                path.parent.mkdir(parents=True)
                path.write_text("time\n")
            record_results.write_otava(tmp)
            build, scan = (Path(tmp) / "otava.yaml").read_text().split('"Scan.c@e@m"')
            self.assertNotIn("alloc_bytes", build)
            self.assertIn("alloc_bytes", scan)

    def test_a_regression_of_the_build_opens_no_issue(self):
        with tempfile.TemporaryDirectory() as tmp:
            token = Path(tmp) / "token"
            token.write_text("t")
            nightly.save(Path(tmp) / "changes.json", [{"benchmark": buildtime.BENCHMARK, "status": "regression", "kind": "regression"}])
            with patch.object(nightly, "github", side_effect=AssertionError("opened an issue")):
                nightly.issues(Namespace(results=tmp, repo="o/n", token_file=str(token)))
            change, = json.loads((Path(tmp) / "changes.json").read_text())
            self.assertEqual(change["issue"], "")


if __name__ == "__main__":
    unittest.main()
