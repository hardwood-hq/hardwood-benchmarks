#!/usr/bin/env python3
"""Record one Hardwood version's regression run into a results repository for Apache Otava.

Usage: record-results.py OUT VERSION --results DIR --hardwood-repo DIR [--summary FILE] [--backfill]

OUT is run-regression.sh's output directory, VERSION the version it ran, DIR the directory of
the machine the run's manifest names in a checkout of hardwood-benchmark-results, and
--hardwood-repo a Hardwood clone, where the commit a version was built from gives each row its
time. Run from the benchmarks checkout that produced OUT.

Per contender one row is added to series/<machine epoch>/<Benchmark>/<contender>@<epoch>.csv,
or to its .unsettled.csv twin when settling.py calls it not settled or bimodal: the commit's
time, commit, version, when the run began, its verdict, and the metrics RegressionProfiler
recorded (the median of the forks' mean time and its spread, each fork's mean, and the
median CPU, caller CPU, JIT, GC and allocation per operation and the largest heap-after-collection peak over the
measurement iterations of every fork). A series is kept in the order of its rows' time, the
measured commit's, since Otava reads rows in file order: an older version recorded later
lands before the newer ones. The run's raw results go to runs/<start>-<version>/.
--backfill records a contender only if its series holds no settled row of the commit yet, so
that a backfill of one script adds no second row to the series of the commit's other
contenders, while a commit whose row did not settle can be measured again; a night's own run
of a commit already recorded adds its row. --summary writes what was recorded as JSON: the commit, the version, the machine epoch, and
per contender its benchmark, script, series file and whether its series is new.
otava.yaml is written again from every series file, one Otava test per file.

A contender's epoch hashes what it measures: its script's preset and the iteration counts
every preset shares, the warmup its script gives it alone (BENCH_REGRESSION_WARMUP_FOR) if any, its benchmark method's source and a digest of each piece of the
benchmarks' own code the method reaches (benchcode.py), its parameters and the files it reads,
each by name and size to three significant figures, as the benchmark declares them in its
meta sidecar (`fixture`, or `fixture.<contender>` for a contender that reads other files), and the emulated
endpoint it talks to, where its meta sidecar declares one (`endpoint`, `latencyMs`, `bandwidthKBps`). A machine epoch hashes the manifest's description of the
machine and JVM, MACHINE_KEYS, the kernel left out. The epoch of Hardwood's own build (run-build.sh)
hashes that script's preset alone: Hardwood's tests are what its series follows. A new hash of either starts a new series,
so that no series mixes two definitions or machines.

Before recording, every machine epoch already in DIR is hashed again under MACHINE_KEYS, and a
series of one whose hash changed moves to the new one, its rows merged into a series already
there: a change to MACHINE_KEYS keeps the rows recorded before it.
"""
import argparse
import csv
import datetime
import glob
import hashlib
import io
import json
import os
import re
import shutil
import statistics
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import benchcode  # noqa: E402
import buildtime  # noqa: E402
import settling  # noqa: E402

SCHEMA = 1
COLUMNS = ["time", "commit", "version", "run", "schema", "verdict", "wall_ms", "wall_spread_pct",
           "wall_forks_ms", "cpu_ms", "jit_ms", "gc_ms", "alloc_bytes", "live_bytes", "caller_ms", "tests"]
OTAVA_METRICS = {"wall_ms": -1, "cpu_ms": -1, "alloc_bytes": -1}
BUILD_METRICS = {metric: -1 for metric in buildtime.MAGNITUDES}
# The kernel is left out: Fedora ships one every few weeks, and a series that restarted with each
# would rarely hold enough rows for Otava. Each run's manifest still records it, and a step a
# kernel causes shows as a change point that the confirmation run, on one kernel, refutes.
MACHINE_KEYS = ["cpu", "cores", "microcode", "java", "jvm_flags", "governor", "max_freq_khz",
                "no_turbo", "boost"]
# Keys added after machines had recorded: hashed only where the machine has them, so the epochs of
# the machines without them keep their hash.
OPTIONAL_KEYS = {"boost"}


def machine_of(described):
    """The part of a manifest (or a machine epoch's file) that the machine epoch hashes."""
    return {k: described.get(k) for k in MACHINE_KEYS if k not in OPTIONAL_KEYS or described.get(k) is not None}


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()[:12]


def shell_value(script, name):
    """The single-quoted value of a `NAME='...'` line of a run script, "" without one."""
    with open(script) as f:
        m = re.search(r"^{}='([^']*)'".format(name), f.read(), re.M)
    return m.group(1) if m else ""


def warmup_for(script):
    """{method: warmup iterations} of the contenders script `run-<script>.sh` warms up for a count
    of their own (its BENCH_REGRESSION_WARMUP_FOR)."""
    spec = shell_value("run-{}.sh".format(script), "BENCH_REGRESSION_WARMUP_FOR")
    return {method: int(count) for method, count in (pair.split("=", 1) for pair in spec.split())}


def common_preset():
    with open("bench-common.sh") as f:
        m = re.search(r"local common=\(([^)]*)\)", f.read())
    return m.group(1)


def method_source(cls, method):
    """The source of benchmark method `method` of class `cls`, whitespace collapsed."""
    for path in glob.glob("src/main/java/**/{}.java".format(cls), recursive=True):
        with open(path) as f:
            text = f.read()
        m = re.search(r"public\s+[\w<>\[\], .]+\s+{}\s*\(".format(re.escape(method)), text)
        if not m:
            continue
        depth, i = 0, text.index("{", m.end())
        for j in range(i, len(text)):
            depth += {"{": 1, "}": -1}.get(text[j], 0)
            if depth == 0:
                return " ".join(text[m.start():j + 1].split())
    raise SystemExit("record-results: no method {} in {}".format(method, cls))


def fixture_size(size):
    """A fixture's size to three significant figures: the version that writes a fixture leaves
    its name in the file's metadata, so its exact size differs by a few hundred bytes with the
    version that first ran the benchmark, while a change to the data moves it further."""
    return "{:.3g}".format(float(size))


def fixture_of(fields, cls, contender):
    """{file name: size} of the files `contender` reads, from the first of the meta lines
    `fixture.<contender>`, `fixture.<method>` and `fixture` there is; fails without one."""
    method = contender.split("[", 1)[0]
    for key in ("fixture." + contender, "fixture." + method, "fixture"):
        if key in fields:
            files = [f.rsplit(":", 1) for f in fields[key].split(",") if f]
            return {name: fixture_size(size) for name, size in files}
    raise SystemExit("record-results: the meta of {} declares no fixture for {}".format(cls, contender))


def scripts_by_file(out):
    """{results file name: [scripts that wrote it]} from run-regression.sh's files.txt."""
    found = {}
    with open(os.path.join(out, "files.txt")) as f:
        for line in f:
            script, name = line.split()
            found.setdefault(name, [])
            if script not in found[name]:
                found[name].append(script)
    return found


def script_of(cls, method, scripts):
    """Which of `scripts` timed `method`: the one whose regression contenders it matches."""
    for script in scripts:
        include = shell_value("run-{}.sh".format(script), "BENCH_REGRESSION_INCLUDE") or "hardwood"
        if re.search(include, cls + "." + method):
            return script
    raise SystemExit("record-results: no script of {} times {}.{}".format(scripts, cls, method))


# The meta keys that describe an emulated endpoint: the servers, their versions and cores, and
# the latency and bandwidth it applies.
ENDPOINT_KEYS = ("endpoint", "latencyMs", "bandwidthKBps")


def meta(run, cls):
    fields = {}
    path = os.path.join(run, "bench-meta-{}.tsv".format(cls))
    if os.path.exists(path):
        with open(path) as f:
            for line in f:
                cols = line.rstrip("\n").split("\t")
                if len(cols) >= 2:
                    fields[cols[0]] = cols[1]
    return fields


def metric_rows(run):
    """{(class, contender): [measurement records]} of one run's RegressionProfiler files."""
    found = {}
    for path in glob.glob(os.path.join(run, "bench-metrics-*.jsonl")):
        with open(path) as f:
            for line in f:
                if line.strip():
                    r = json.loads(line)
                    if r["phase"] == "measurement":
                        cls = r["benchmark"].rsplit(".", 2)[-2]
                        found.setdefault((cls, settling.contender_name(r["benchmark"], r["params"])), []).append(r)
    return found


def median_of(records, field):
    values = [r[field] for r in records if r.get(field) is not None]
    return statistics.median(values) if values else None


def number(value, digits=6):
    return "" if value is None else "{:.{}g}".format(value, digits)


def summarise(out, version):
    """What a run of `version` in run-regression.sh's output `out` measured, as recording keys and
    values it: the manifest, the machine epoch and its description, and per contender its
    benchmark, script, definition, epoch, verdict and values. Reads nothing but `out` and this
    checkout's scripts and sources."""
    with open(os.path.join(out, "manifest.json")) as f:
        manifest = json.load(f)
    machine = machine_of(manifest)
    vdir = os.path.join(out, version)
    runs = sorted(d for d in glob.glob(os.path.join(vdir, "run-*")) if os.path.isdir(d))
    if not runs:
        raise SystemExit("record-results: no runs of {} in {}".format(version, out))
    verdicts = settling.verdicts(runs)
    files = scripts_by_file(out)
    records, metas = {}, {}
    for run in runs:
        for key, rows in metric_rows(run).items():
            records.setdefault(key, []).extend(rows)
            metas.setdefault(key[0], meta(run, key[0]))

    common = common_preset()
    sources = benchcode.Sources(*benchcode.working_tree())
    contenders = []
    for (cls, contender), rows in sorted(records.items()):
        method = contender.split("[", 1)[0]
        params = sorted({json.dumps(r["params"], sort_keys=True) for r in rows})
        if cls == buildtime.BENCHMARK:
            script = "build"
            definition = {"script": script, "preset": shell_value("run-build.sh", "BENCH_REGRESSION_PRESET")}
        else:
            script = script_of(cls, method, files.get("bench-metrics-{}.jsonl".format(cls), []))
            definition = {"script": script, "preset": shell_value("run-{}.sh".format(script), "BENCH_REGRESSION_PRESET"),
                          "common": common, "method": method_source(cls, method), "params": params,
                          "fixture": fixture_of(metas[cls], cls, contender), "code": benchcode.code_of(sources, cls, method)}
        # Only a contender with a warmup of its own hashes it, so the others keep their epoch.
        own_warmup = warmup_for(script).get(method)
        if own_warmup is not None:
            definition["warmup"] = own_warmup
        # Likewise the emulated endpoint a contender reads from or writes to, which only the S3
        # benchmarks declare.
        if "endpoint" in metas[cls]:
            definition["endpoint"] = {key: metas[cls].get(key) for key in ENDPOINT_KEYS}
        by_fork = {}
        for r in rows:
            by_fork.setdefault(r["fork"], []).append(r["score"])
        fork_means = [statistics.mean(v) for v in by_fork.values()]
        wall = statistics.median(fork_means)
        live = [r["liveBytes"] for r in rows if r["liveBytes"] is not None]
        contenders.append({
            "benchmark": cls, "contender": contender, "script": script, "definition": definition,
            "epoch": "e" + digest(definition), "verdict": verdicts.get((cls, contender), ""),
            "wall_ms": wall,
            "wall_spread_pct": (max(fork_means) - min(fork_means)) / 2 / wall * 100 if len(fork_means) > 1 else None,
            "wall_forks_ms": fork_means,
            "cpu_ms": median_of(rows, "cpuMs"), "jit_ms": median_of(rows, "jitMs"), "gc_ms": median_of(rows, "gcMs"),
            "alloc_bytes": median_of(rows, "allocBytes"), "live_bytes": max(live) if live else None,
            "caller_ms": median_of(rows, "callerMs"), "tests": median_of(rows, "tests")})
    return {"manifest": manifest, "machine": machine, "machine_epoch": "m" + digest(machine), "runs": runs,
            "metas": metas, "contenders": contenders}


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("out")
    parser.add_argument("version")
    parser.add_argument("--results", required=True)
    parser.add_argument("--hardwood-repo", required=True)
    parser.add_argument("--summary")
    parser.add_argument("--backfill", action="store_true")
    args = parser.parse_args()

    rekey(args.results)
    summary = summarise(args.out, args.version)
    manifest, machine_epoch, runs = summary["manifest"], summary["machine_epoch"], summary["runs"]
    if manifest.get("machine") != os.path.basename(os.path.abspath(args.results)):
        raise SystemExit("record-results: the run is of machine {!r}, not of {}".format(manifest.get("machine"), args.results))
    machine_epochs = os.path.join(args.results, "machine-epochs")
    os.makedirs(machine_epochs, exist_ok=True)
    with open(os.path.join(machine_epochs, machine_epoch + ".json"), "w") as f:
        json.dump(summary["machine"], f, indent=2, sort_keys=True)

    metas = summary["metas"]
    if not metas:
        raise SystemExit("record-results: the run recorded no benchmark results")
    built = metas[next(iter(metas))].get("hardwood", "")
    m = re.search(r"\(([0-9a-f]{7,40})\)", built)
    if not m:
        raise SystemExit("record-results: the runs record no Hardwood commit ({!r})".format(built))
    commit = subprocess.run(["git", "-C", args.hardwood_repo, "rev-parse", m.group(1)],
                            capture_output=True, text=True, check=True).stdout.strip()
    time = subprocess.run(["git", "-C", args.hardwood_repo, "show", "-s", "--format=%cI", commit],
                          capture_output=True, text=True, check=True).stdout.strip()

    recorded = []
    for c in summary["contenders"]:
        cls, contender, epoch, verdict = c["benchmark"], c["contender"], c["epoch"], c["verdict"]
        series = os.path.join(args.results, "series", machine_epoch, cls)
        base = os.path.join(series, "{}@{}".format(contender, epoch))
        if args.backfill and holds_settled(base, commit):
            print("record-results: {}.{} already holds a settled row of {}; not recorded".format(cls, contender, commit[:9]))
            continue
        epochs = os.path.join(args.results, "epochs", cls, contender)
        os.makedirs(epochs, exist_ok=True)
        with open(os.path.join(epochs, epoch + ".json"), "w") as f:
            json.dump(c["definition"], f, indent=2, sort_keys=True)
        row = {"time": time, "commit": commit, "version": args.version, "run": manifest["started"],
               "schema": SCHEMA, "verdict": verdict, "wall_ms": number(c["wall_ms"]),
               "wall_spread_pct": number(c["wall_spread_pct"], 3),
               "wall_forks_ms": ";".join(number(v) for v in c["wall_forks_ms"]),
               "cpu_ms": number(c["cpu_ms"]), "jit_ms": number(c["jit_ms"]), "gc_ms": number(c["gc_ms"]),
               "alloc_bytes": number(c["alloc_bytes"]), "live_bytes": number(c["live_bytes"]),
               "caller_ms": number(c["caller_ms"]), "tests": number(c["tests"])}
        os.makedirs(series, exist_ok=True)
        new = not os.path.exists(base + ".csv") and not os.path.exists(base + ".unsettled.csv")
        add_row(base + (".unsettled.csv" if verdict else ".csv"), row)
        recorded.append({"benchmark": cls, "contender": contender, "script": c["script"], "epoch": epoch,
                         "file": os.path.relpath(base + ".csv", args.results), "verdict": verdict, "new": new})

    raw = os.path.join(args.results, "runs", "{}-{}".format(manifest["started"].replace(":", ""), args.version))
    os.makedirs(raw, exist_ok=True)
    shutil.copy(os.path.join(args.out, "manifest.json"), raw)
    for name in ("tables.md", "not-run.txt", "progress.log"):
        if os.path.exists(os.path.join(args.out, name)):
            shutil.copy(os.path.join(args.out, name), raw)
    for run in runs:
        dest = os.path.join(raw, os.path.basename(run))
        os.makedirs(dest, exist_ok=True)
        for path in glob.glob(os.path.join(run, "bench-*")):
            shutil.copy(path, dest)

    write_otava(args.results)
    if args.summary:
        with open(args.summary, "w") as f:
            json.dump({"commit": commit, "version": args.version, "time": time, "machine": machine_epoch,
                       "run": manifest["started"], "contenders": recorded}, f, indent=2)
    print("recorded {} contenders of {} ({}) at {}, machine {}".format(len(recorded), args.version, commit[:9], time,
                                                                      machine_epoch))


def rekey(results):
    """Moves the series of every machine epoch whose hash under MACHINE_KEYS changed to the new
    one, merging rows into a series already there, and updates changes.json; the old machine
    file stays, for the reports that link it."""
    moved = {}
    for path in sorted(glob.glob(os.path.join(results, "machine-epochs", "*.json"))):
        old = os.path.basename(path)[:-len(".json")]
        with open(path) as f:
            described = json.load(f)
        machine = machine_of(described)
        new = "m" + digest(machine)
        if new == old:
            continue
        target = os.path.join(results, "machine-epochs", new + ".json")
        if not os.path.exists(target):
            with open(target, "w") as f:
                json.dump(machine, f, indent=2, sort_keys=True)
        source = os.path.join(results, "series", old)
        for series in sorted(glob.glob(os.path.join(source, "*", "*.csv"))):
            dest = os.path.join(results, "series", new, os.path.relpath(series, source))
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(series, newline="") as f:
                for row in csv.DictReader(f):
                    add_row(dest, row)
            os.remove(series)
            moved[os.path.relpath(series, results)] = os.path.relpath(dest, results)
        if os.path.isdir(source):
            shutil.rmtree(source)
        if moved:
            print("record-results: moved the series of machine epoch {} to {}".format(old, new))
    changes_path = os.path.join(results, "changes.json")
    if moved and os.path.exists(changes_path):
        with open(changes_path) as f:
            changes = json.load(f)
        for change in changes:
            if change["file"] in moved:
                change["file"] = moved[change["file"]]
                change["machine"] = change["file"].split("/")[1]
                cls, name = change["file"].split("/")[2:]
                change["test"] = "{}.{}@{}".format(cls, name[:-len(".csv")], change["machine"])
        with open(changes_path, "w") as f:
            json.dump(changes, f, indent=2, sort_keys=True)
            f.write("\n")


def holds_settled(base, commit):
    """Whether the series `base` holds a settled row of `commit`."""
    if not os.path.exists(base + ".csv"):
        return False
    with open(base + ".csv", newline="") as f:
        return any(r["commit"] == commit for r in csv.DictReader(f))


def add_row(path, row):
    """Adds `row` to the series file `path`, keeping its rows in the order of their time and
    then of their run; a row of the same run and commit is replaced."""
    rows = []
    if os.path.exists(path):
        with open(path, newline="") as f:
            rows = [r for r in csv.DictReader(f) if (r["run"], r["commit"]) != (row["run"], row["commit"])]
    rows.append({k: str(v) for k, v in row.items()})
    rows.sort(key=lambda r: (instant(r["time"]), r["run"]))
    # Written only once complete: a row the columns do not fit must not cost the series its rows.
    text = io.StringIO()
    writer = csv.DictWriter(text, fieldnames=COLUMNS, restval="")
    writer.writeheader()
    writer.writerows(rows)
    with open(path, "w", newline="") as f:
        f.write(text.getvalue())


def instant(iso):
    """An ISO 8601 time with offset as UTC seconds, so that offsets sort alike."""
    return datetime.datetime.fromisoformat(iso.replace("Z", "+00:00")).timestamp()


def write_otava(results):
    """otava.yaml: one test per series file, its time column, the commit and version as
    attributes, and the metrics Otava looks for change points in, all better when lower."""
    lines = ["# Written by hardwood-benchmarks' charts/record-results.py; one test per series file.",
             "tests:"]
    for path in sorted(glob.glob(os.path.join(results, "series", "*", "*", "*.csv"))):
        if path.endswith(".unsettled.csv"):
            continue
        machine, cls, name = os.path.relpath(path, os.path.join(results, "series")).split(os.sep)
        test = "{}.{}@{}".format(cls, name[:-len(".csv")], machine)
        lines += ["  {}:".format(json.dumps(test)),
                  "    type: csv",
                  "    file: {}".format(json.dumps(os.path.relpath(path, results))),
                  "    time_column: time",
                  "    attributes: [commit, version]",
                  "    metrics:"]
        lines += ["      {}:".format(m) + "\n        direction: {}".format(d) for m, d in (BUILD_METRICS if cls == buildtime.BENCHMARK else OTAVA_METRICS).items()]
    with open(os.path.join(results, "otava.yaml"), "w") as f:
        f.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
