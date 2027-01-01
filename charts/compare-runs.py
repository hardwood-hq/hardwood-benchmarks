#!/usr/bin/env python3
"""Difference two benchmark snapshots and report what moved.

Given a BASE and a NEW snapshot — each either a run directory (holding
`bench-throughput-<Benchmark>.tsv` and its `bench-meta` sidecar) or a parent
directory of `run-*` repeats — this prints, per benchmark and pass, every
contender's base time, new time, and the change between them.

A single run is not evidence of a change: run-to-run variance on a shared host is
~5-10%. So a delta is called only when it clears a noise band:

  - Both sides repeats (n >= 2): the band is half of each side's own observed
    spread, (max - min) / median, added together, and at least --min-band
    (default 3%), since a few repeats understate the spread.
  - Either side a single run: the band is --threshold (default 5%), and the
    report says so, because nothing in the snapshots measures the noise.

Times are `ms_per_op`, so a negative delta is faster. Contenders present on only
one side are listed separately rather than silently dropped, as are benchmarks.

A benchmark that writes files records each file's size in its meta sidecar
(`bytes.<file>`), and a version that writes larger files regressed even where its
time did not move. Sizes do not vary between runs, so a change is called when it
exceeds --size-tolerance (default 1%) rather than a noise band.

Usage:
    # two publication directories, each holding run-1/ run-2/ run-3/
    python charts/compare-runs.py publications/2026-06-25-hardwood-1.0 publications/2026-09-10-hardwood-1.1

    # two single runs, with an explicit noise threshold
    python charts/compare-runs.py --threshold 8 old-run target

    # machine-readable, and non-zero exit if a Hardwood contender regressed
    python charts/compare-runs.py --format tsv --include hardwood \
        --fail-on-regression base new

Stdlib only; no third-party dependencies.
"""

import argparse
import glob
import os
import re
import statistics

import settling
import sys


# --- loading ---------------------------------------------------------------

def snapshot_dirs(path):
    """The run directories a snapshot argument names.

    A directory holding bench-throughput-*.tsv is itself one run; otherwise its
    run-* children are the repeats. Returns (dirs, is_repeats).
    """
    if not os.path.isdir(path):
        sys.exit("compare-runs: not a directory: " + path)
    if glob.glob(os.path.join(path, "bench-throughput-*.tsv")):
        return [path], False
    runs = sorted(d for d in glob.glob(os.path.join(path, "run-*")) if os.path.isdir(d))
    runs = [d for d in runs if glob.glob(os.path.join(d, "bench-throughput-*.tsv"))]
    if not runs:
        sys.exit("compare-runs: no bench-throughput-*.tsv in {} or its run-* subdirectories"
                 .format(path))
    return runs, True


def load(path):
    """Load a snapshot into {benchmark: {(pass, contender): [ms, ...]}} plus meta.

    Meta is taken from the first run; the sidecars are identical across repeats.
    """
    runs, _ = snapshot_dirs(path)
    samples = {}
    order = {}
    meta = {}
    for run in runs:
        for tsv in sorted(glob.glob(os.path.join(run, "bench-throughput-*.tsv"))):
            with open(tsv) as f:
                for line in f:
                    cols = line.rstrip("\n").split("\t")
                    if len(cols) < 4 or cols[0] == "pass":
                        continue
                    pass_, benchmark, contender, ms = cols[0], cols[1], cols[2], cols[3]
                    try:
                        value = float(ms)
                    except ValueError:
                        continue
                    key = (pass_, contender)
                    by_bench = samples.setdefault(benchmark, {})
                    if key not in by_bench:
                        by_bench[key] = []
                        order.setdefault(benchmark, []).append(key)
                    by_bench[key].append(value)

            name = os.path.basename(tsv).replace("bench-throughput-", "").replace(".tsv", "")
            sidecar = os.path.join(run, "bench-meta-{}.tsv".format(name))
            if name not in meta and os.path.exists(sidecar):
                fields = {}
                with open(sidecar) as f:
                    for line in f:
                        cols = line.rstrip("\n").split("\t")
                        if len(cols) >= 2:
                            fields[cols[0]] = cols[1]
                meta[name] = fields
    return {"runs": runs, "samples": samples, "order": order, "meta": meta,
            "verdicts": settling.verdicts(runs), "forks": settling.fork_means(runs)}


# --- statistics ------------------------------------------------------------

def spread_pct(values):
    """Observed run-to-run spread as a percentage of the median, or None."""
    if len(values) < 2:
        return None
    median = statistics.median(values)
    if median == 0:
        return None
    return (max(values) - min(values)) / median * 100.0


def compare(base_values, new_values, threshold, min_band=0.0):
    """(delta%, band%, verdict, band_measured) for one contender. A measured band is
    never narrower than min_band: a spread over a handful of repeats underestimates
    the noise, and a 0.1% band calls every flicker a change."""
    base_median = statistics.median(base_values)
    new_median = statistics.median(new_values)
    delta = (new_median - base_median) / base_median * 100.0 if base_median else 0.0

    base_spread = spread_pct(base_values)
    new_spread = spread_pct(new_values)
    if base_spread is not None and new_spread is not None:
        band = max(base_spread / 2.0 + new_spread / 2.0, min_band)
        measured = True
    else:
        band = threshold
        measured = False

    if abs(delta) <= band:
        verdict = "~same"
    elif delta < 0:
        verdict = "faster"
    else:
        verdict = "slower"
    return base_median, new_median, delta, band, verdict, measured


def compare_benchmark(base, new, benchmark, threshold, min_band, pattern=None, control=None):
    """Compare one benchmark both snapshots hold: (rows, only_base, only_new, drift).

    rows holds one dict per (pass, contender) both sides ran, in the base's order, with
    the medians, delta, band and verdict; a contender matching `control` is left out of
    rows and, when it moved beyond its band, listed in drift instead. only_base and
    only_new list the (pass, contender) keys one side lacks. Contenders not matching
    `pattern` are skipped altogether.
    """
    base_bench = base["samples"].get(benchmark, {})
    new_bench = new["samples"].get(benchmark, {})
    rows, only_base, only_new, drift = [], [], [], []
    for key in base["order"].get(benchmark, []):
        pass_, contender = key
        if pattern and not pattern.search(contender):
            continue
        if key not in new_bench:
            only_base.append(key)
            continue
        # Each fork's mean where the runs recorded forks: three JVMs give a measured band even
        # from a single run.
        fork_key = (benchmark, contender)
        base_values = base["forks"].get(fork_key, base_bench[key])
        new_values = new["forks"].get(fork_key, new_bench[key])
        if len(base_values) < 2 or len(new_values) < 2:
            base_values, new_values = base_bench[key], new_bench[key]
        base_ms, new_ms, delta, band, verdict, measured = compare(
            base_values, new_values, threshold, min_band)
        # A time measured before the contender settled, or split between forks that took
        # different JIT decisions, supports no verdict either way.
        for side in (base, new):
            if side["verdicts"].get(fork_key) == "not settled" or (
                    side["verdicts"].get(fork_key) == "bimodal" and verdict != "not settled"):
                verdict = side["verdicts"][fork_key]
        row = {"pass": pass_, "contender": contender, "base_ms": base_ms,
               "new_ms": new_ms, "delta": delta, "band": band,
               "verdict": verdict, "measured": measured}
        if control and control.search(contender):
            if verdict != "~same":
                drift.append(row)
            continue
        rows.append(row)
    for key in new["order"].get(benchmark, []):
        if pattern and not pattern.search(key[1]):
            continue
        if key not in base_bench:
            only_new.append(key)
    return rows, only_base, only_new, drift


# --- reporting -------------------------------------------------------------

# Benchmarks whose meta sidecar records the bytes of each file they wrote, as `bytes.<file>`.
# Other benchmarks use the `bytes.` prefix for what they fetched, which a version is free to
# trade against requests.
WRITES_FILES = {"WriteBenchmark", "FloatEncodingBenchmark"}


def compare_sizes(base, new, benchmark, tolerance):
    """The written sizes both snapshots recorded for `benchmark`, each with its change in
    percent and a verdict against `tolerance`: `larger`, `smaller` or `~same`. Empty for a
    benchmark that writes no files."""
    if benchmark not in WRITES_FILES:
        return []
    b = base["meta"].get(benchmark, {})
    n = new["meta"].get(benchmark, {})
    rows = []
    for key in sorted(k for k in b if k.startswith("bytes.") and k in n):
        base_bytes, new_bytes = int(b[key]), int(n[key])
        delta = (new_bytes - base_bytes) / base_bytes * 100.0
        verdict = "larger" if delta > tolerance else "smaller" if delta < -tolerance else "~same"
        rows.append({"file": key[len("bytes."):], "base_bytes": base_bytes, "new_bytes": new_bytes,
                     "delta": delta, "verdict": verdict})
    return rows


def meta_line(label, snap, benchmark):
    fields = snap["meta"].get(benchmark, {})
    parts = [
        fields.get("hardwood", "hardwood version unrecorded"),
        fields.get("java", "?"),
        fields.get("machine", "?"),
        "{} threads".format(fields["threads"]) if fields.get("threads") else "threads unrecorded",
        "{} run{}".format(len(snap["runs"]), "" if len(snap["runs"]) == 1 else "s"),
    ]
    return "  {:<5} {}".format(label, "   ".join(parts))


def warnings_for(base, new, benchmark):
    """Comparability problems worth saying out loud before any number is read."""
    out = []
    b = base["meta"].get(benchmark, {})
    n = new["meta"].get(benchmark, {})
    for key, why in (("machine", "different hardware"), ("java", "different JVM"),
                     ("threads", "a different pool size"), ("flink", "a different Flink"),
                     ("s3", "different S3 latency or bandwidth")):
        if b.get(key) and n.get(key) and b[key] != n[key]:
            out.append("{}: {} vs {} — {}, the delta is not attributable to Hardwood"
                       .format(key, b[key], n[key], why))
    if b.get("hardwood") and b.get("hardwood") == n.get("hardwood"):
        out.append("both snapshots record hardwood {} — this compares a build with itself"
                   .format(b["hardwood"]))
    if b.get("fixture") and n.get("fixture") and b["fixture"] != n["fixture"]:
        out.append("fixture: other files, or files of another size — the two runs read different data")
    for key in ("rows", "bytes", "values", "compression", "window", "preset", "scaleFactor", "eventRows"):
        if b.get(key) and n.get(key) and b[key] != n[key]:
            out.append("{}: {} vs {} — the two runs read different data"
                       .format(key, b[key], n[key]))
    return out


def report_text(rows, base, new, benchmark, only_base, only_new, out, changes_only=False, drift=(),
                sizes=(), tolerance=1.0):
    print("\n{}".format(benchmark), file=out)
    print(meta_line("base", base, benchmark), file=out)
    print(meta_line("new", new, benchmark), file=out)

    for warning in warnings_for(base, new, benchmark):
        print("  WARNING  {}".format(warning), file=out)
    for r in drift:
        print("  WARNING  control {} [{}] moved {:+.1f}% (band {:.1f}%): the machine or run "
              "configuration drifted, so this benchmark's verdicts are not attributable to Hardwood"
              .format(r["contender"], r["pass"], r["delta"], r["band"]), file=out)

    if changes_only:
        moved = [r for r in rows if r["verdict"] != "~same"]
        print("  {} compared: {} slower, {} faster, {} within noise, {} not settled or bimodal".format(
            len(rows), sum(r["verdict"] == "slower" for r in rows),
            sum(r["verdict"] == "faster" for r in rows),
            sum(r["verdict"] == "~same" for r in rows),
            sum(r["verdict"] in ("not settled", "bimodal") for r in rows)), file=out)
        rows = moved
        if not rows:
            rows = None

    if rows is None:
        pass
    elif not rows:
        print("  (no contender measured on both sides)", file=out)
    else:
        width = max(len(r["contender"]) for r in rows)
        pass_width = max(len(r["pass"]) for r in rows)
        print("", file=out)
        print("  {:<{pw}}  {:<{w}}  {:>10}  {:>10}  {:>8}  {:>7}  {}".format(
            "pass", "contender", "base ms", "new ms", "delta", "band", "verdict",
            pw=pass_width, w=width), file=out)
        for r in rows:
            print("  {:<{pw}}  {:<{w}}  {:>10.3f}  {:>10.3f}  {:>+7.1f}%  {:>6.1f}%  {}".format(
                r["pass"], r["contender"], r["base_ms"], r["new_ms"], r["delta"],
                r["band"], r["verdict"], pw=pass_width, w=width), file=out)

        if not all(r["measured"] for r in rows):
            print("  band is the --threshold default, not a measured spread: "
                  "at least one side is a single run", file=out)

    report_sizes(sizes, tolerance, changes_only, out)

    for pass_, contender in only_base:
        print("  only in base:  {} [{}]".format(contender, pass_), file=out)
    for pass_, contender in only_new:
        print("  only in new:   {} [{}]".format(contender, pass_), file=out)


def report_sizes(sizes, tolerance, changes_only, out):
    if not sizes:
        return
    if changes_only:
        print("  {} written size{} compared: {} larger, {} smaller, {} within ±{:g}%".format(
            len(sizes), "" if len(sizes) == 1 else "s", sum(s["verdict"] == "larger" for s in sizes),
            sum(s["verdict"] == "smaller" for s in sizes), sum(s["verdict"] == "~same" for s in sizes),
            tolerance), file=out)
        sizes = [s for s in sizes if s["verdict"] != "~same"]
        if not sizes:
            return
    width = max(len("written"), max(len(s["file"]) for s in sizes))
    print("", file=out)
    print("  {:<{w}}  {:>12}  {:>12}  {:>8}  {}".format(
        "written", "base bytes", "new bytes", "delta", "verdict", w=width), file=out)
    for s in sizes:
        print("  {:<{w}}  {:>12,}  {:>12,}  {:>+7.2f}%  {}".format(
            s["file"], s["base_bytes"], s["new_bytes"], s["delta"], s["verdict"], w=width), file=out)


def report_tsv(rows, benchmark, out):
    for r in rows:
        print("\t".join([
            benchmark, r["pass"], r["contender"],
            "{:.3f}".format(r["base_ms"]), "{:.3f}".format(r["new_ms"]),
            "{:.2f}".format(r["delta"]), "{:.2f}".format(r["band"]),
            r["verdict"], "measured" if r["measured"] else "threshold",
        ]), file=out)


# --- main ------------------------------------------------------------------

def main():
    parser = argparse.ArgumentParser(
        description="Difference two benchmark snapshots and report what moved.")
    parser.add_argument("base", help="baseline snapshot (a run dir, or a dir of run-* repeats)")
    parser.add_argument("new", help="snapshot to compare against the baseline")
    parser.add_argument("--threshold", type=float, default=5.0,
                        help="noise band in percent when a side has no repeats (default 5)")
    parser.add_argument("--include", metavar="REGEX",
                        help="restrict to contenders matching REGEX")
    parser.add_argument("--format", choices=("text", "tsv"), default="text",
                        help="text report (default) or machine-readable TSV")
    parser.add_argument("--fail-on-regression", action="store_true",
                        help="exit 1 if any reported contender is slower, or a written file larger")
    parser.add_argument("--size-tolerance", type=float, default=1.0,
                        help="change in percent beyond which a written file is larger or smaller (default 1)")
    parser.add_argument("--min-band", type=float, default=3.0,
                        help="floor in percent for a band measured from repeats (default 3)")
    parser.add_argument("--changes-only", action="store_true",
                        help="list only contenders that moved beyond the noise band, with a tally per benchmark")
    parser.add_argument("--control", metavar="REGEX",
                        help="contenders whose version is pinned (e.g. ^(parquetJava|avro|arrow)): a move beyond "
                             "the band is reported as drift, not as a verdict, and never counts as a regression")
    args = parser.parse_args()

    base = load(args.base)
    new = load(args.new)
    pattern = re.compile(args.include) if args.include else None
    control = re.compile(args.control) if args.control else None

    if args.format == "tsv":
        print("benchmark\tpass\tcontender\tbase_ms\tnew_ms\tdelta_pct\tband_pct\tverdict\tband_source")

    benchmarks = sorted(set(base["samples"]) | set(new["samples"]))
    regressed = 0
    compared = 0
    sizes_compared = 0
    grown = 0

    for benchmark in benchmarks:
        base_bench = base["samples"].get(benchmark, {})
        new_bench = new["samples"].get(benchmark, {})
        if not base_bench or not new_bench:
            side = "new" if base_bench else "base"
            print("\n{}: present only in {} — not compared".format(benchmark, side),
                  file=sys.stderr)
            continue

        rows, only_base, only_new, drift = compare_benchmark(
            base, new, benchmark, args.threshold, args.min_band, pattern, control)
        sizes = compare_sizes(base, new, benchmark, args.size_tolerance)
        compared += len(rows)
        regressed += sum(r["verdict"] == "slower" for r in rows)
        sizes_compared += len(sizes)
        grown += sum(s["verdict"] == "larger" for s in sizes)

        if args.format == "tsv":
            report_tsv(rows, benchmark, sys.stdout)
        else:
            report_text(rows, base, new, benchmark, only_base, only_new, sys.stdout,
                        args.changes_only, drift, sizes, args.size_tolerance)

    if args.format == "text":
        summary = "\n{} contender{} compared, {} slower".format(
            compared, "" if compared == 1 else "s", regressed)
        if sizes_compared:
            summary += "; {} written size{} compared, {} larger".format(
                sizes_compared, "" if sizes_compared == 1 else "s", grown)
        print(summary)

    if args.fail_on_regression and (regressed or grown):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
