#!/usr/bin/env python3
"""Times builds of Hardwood for run-build.sh, and names what the series of them hold.

Usage: buildtime.py --tree DIR --version V --commit SHA --out DIR --logs DIR
                    [--warmup N] [--builds N] -- MAVEN-ARGUMENT...

Runs `./mvnw MAVEN-ARGUMENT...` in the Hardwood checkout --tree, --warmup times without
recording it and then --builds times, each from a tree without build output. Writes to --out the files
a benchmark writes, so that recording, tables and side-by-side runs take a build as one more
contender: bench-metrics-HardwoodBuild.jsonl with one record per timed build, each a fork of
one iteration, bench-throughput-HardwoodBuild.tsv and bench-meta-HardwoodBuild.tsv. A build
that fails or exceeds TIMEOUT_S ends the run with exit 1, writing none of them.

A record holds the build's wall time and the CPU time of Maven and every process it started
and waited for, test JVMs included, both in ms, and the number of tests it ran, by the totals
in its log. Containers of the integration tests are started by Podman, so their CPU time is
not in it.
"""
import argparse
import glob
import json
import os
import re
import resource
import shutil
import signal
import statistics
import subprocess
import sys
import time

BENCHMARK = "HardwoodBuild"
CONTENDER = "verify"
# What Otava analyses of a build, with the smallest change it reports: paired builds of one
# commit differ by 2 to 3 %.
MAGNITUDES = {"wall_ms": 0.05, "cpu_ms": 0.05}
TIMEOUT_S = 300
# Testcontainers' reaper removes a test JVM's containers about 10 s after the JVM has ended.
CONTAINERS_GONE_S = 60
# The import sorter's record of the files it has seen: a developer's checkout keeps it.
KEPT_CACHE = ".impsort-cache"
# A clone the tests make unless it is there: kept from the first build on, so that no timed build
# waits for GitHub.
FETCHED = "parquet-testing-runner/target/parquet-testing"


def clean(tree):
    """Removes everything a build left in `tree` but KEPT_CACHE and FETCHED."""
    fetched, aside = os.path.join(tree, FETCHED), tree.rstrip("/") + "-fetched"
    shutil.rmtree(aside, ignore_errors=True)
    if os.path.isdir(fetched):
        os.rename(fetched, aside)
    # -ff: the tests' clone is a repository of its own, which a single -f would leave.
    subprocess.run(["git", "-C", tree, "clean", "-ffdxq", "-e", KEPT_CACHE], check=True)
    if os.path.isdir(aside):
        os.makedirs(os.path.dirname(fetched))
        os.rename(aside, fetched)


# The total Surefire and Failsafe print at the end of each execution; a class's own line goes on.
TOTAL = re.compile(r"\[(?:INFO|WARNING)\] Tests run: (\d+), Failures: \d+, Errors: \d+, Skipped: \d+$")


def tests_in(log):
    """The number of tests the build that wrote `log` ran. Not taken from the report files: a class
    that runs in several executions leaves the report of the last, and an execution can have a
    reports directory of its own."""
    with open(log, errors="replace") as f:
        return sum(int(m.group(1)) for m in (TOTAL.match(line.rstrip()) for line in f) if m)


def container_jvms():
    """The process IDs of the JVMs that run in a Podman container."""
    found = []
    for path in glob.glob("/proc/[0-9]*/comm"):
        process = os.path.dirname(path)
        try:
            with open(path) as comm, open(os.path.join(process, "cgroup")) as cgroup:
                if comm.read().strip() == "java" and "libpod" in cgroup.read():
                    found.append(int(os.path.basename(process)))
        except OSError:
            continue  # it ended meanwhile
    return found


def test_containers():
    """The IDs of Testcontainers' containers in Podman, stopped ones included."""
    if shutil.which("podman") is None:
        return set()
    return set(subprocess.run(["podman", "ps", "-aq", "--filter", "label=org.testcontainers=true"], check=True,
                              capture_output=True, text=True).stdout.split())


def gone_within(seconds):
    deadline = time.monotonic() + seconds
    while container_jvms():
        if time.monotonic() > deadline:
            return False
        time.sleep(0.5)
    return True


def end_containers(others):
    """Waits until the build's containers have ended, and removes those the reaper left; `others`
    are the containers from before the build. A JVM left in one would void the night, keep the
    clock pinned and have every later night skipped."""
    if gone_within(CONTAINERS_GONE_S):
        return
    left = sorted(test_containers() - others)
    print("removing the containers the tests left: {}".format(", ".join(left) or "none found"), flush=True)
    if left:
        subprocess.run(["podman", "rm", "--force", "--time", "0", *left], check=True, stdout=subprocess.DEVNULL)
    if not gone_within(10):
        raise SystemExit("Not recorded: a JVM still runs in a container after the build")


def build(tree, arguments, log):
    """One build of `tree`: its wall and CPU time in ms, and its tests."""
    clean(tree)
    others = test_containers()
    before = resource.getrusage(resource.RUSAGE_CHILDREN)
    started = time.monotonic()
    with open(log, "w") as out:
        process = subprocess.Popen(["./mvnw", "-B", "-ntp", *arguments], cwd=tree, stdout=out,
                                   stderr=subprocess.STDOUT, start_new_session=True)
        try:
            status = process.wait(TIMEOUT_S)
        except subprocess.TimeoutExpired:
            status = None
        finally:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
    wall = (time.monotonic() - started) * 1000
    after = resource.getrusage(resource.RUSAGE_CHILDREN)
    if status != 0:
        with open(log, errors="replace") as f:
            errors = [line.rstrip() for line in f if line.startswith("[ERROR]")][:10]
        print("\n".join(errors), flush=True)
    # Also after a failed build: the caller stops tolerating the containers once this process ends.
    end_containers(others)
    if status != 0:
        raise SystemExit("Not recorded: the build {}, see {}".format(
            "exceeded {} s".format(TIMEOUT_S) if status is None else "failed with exit {}".format(status), log))
    tests = tests_in(log)
    if tests == 0:
        raise SystemExit("Not recorded: the build ran no tests, see {}".format(log))
    cpu = (after.ru_utime + after.ru_stime - before.ru_utime - before.ru_stime) * 1000
    return {"wall": wall, "cpu": cpu, "tests": tests}


def write_results(out, version, commit, builds):
    os.makedirs(out, exist_ok=True)
    with open(os.path.join(out, "bench-metrics-{}.jsonl".format(BENCHMARK)), "w") as f:
        for fork, b in enumerate(builds, 1):
            f.write(json.dumps({"benchmark": "dev.hardwood.build.{}.{}".format(BENCHMARK, CONTENDER), "params": {},
                                "fork": fork, "phase": "measurement", "iteration": 1, "score": b["wall"],
                                "unit": "ms/op", "cpuMs": b["cpu"], "callerMs": None, "jitMs": None, "gcMs": None,
                                "allocBytes": None, "liveBytes": None, "tests": b["tests"]}) + "\n")
    with open(os.path.join(out, "bench-throughput-{}.tsv".format(BENCHMARK)), "w") as f:
        f.write("pass\tbenchmark\tcontender\tms_per_op\n")
        f.write("unpinned\t{}\t{}\t{:.3f}\n".format(BENCHMARK, CONTENDER, statistics.median(b["wall"] for b in builds)))
    with open(os.path.join(out, "bench-meta-{}.tsv".format(BENCHMARK)), "w") as f:
        f.write("hardwood\t{} ({})\npreset\tregression\n".format(version, commit))


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--tree", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--logs", required=True)
    parser.add_argument("--warmup", type=int, default=1)
    parser.add_argument("--builds", type=int, default=3)
    parser.add_argument("arguments", nargs="+")
    args = parser.parse_args()
    if args.warmup < 0 or args.builds < 1:
        parser.error("--warmup takes 0 or more, --builds 1 or more")

    os.makedirs(args.logs, exist_ok=True)
    timed = []
    for i in range(args.warmup + args.builds):
        warmup = i < args.warmup
        name = "warmup-{}".format(i + 1) if warmup else "build-{}".format(i - args.warmup + 1)
        b = build(args.tree, args.arguments, os.path.join(args.logs, name + ".log"))
        print("{}: {:.1f} s, {:.0f} s CPU, {:,} tests".format(name, b["wall"] / 1000, b["cpu"] / 1000, b["tests"]), flush=True)
        if not warmup:
            timed.append(b)
    write_results(args.out, args.version, args.commit, timed)


if __name__ == "__main__":
    sys.exit(main())
