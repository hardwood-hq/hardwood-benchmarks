"""Reports a run of run-flink.sh: report.py RUN_DIR [RESULTS_TSV META_TSV]

Fails if a job did not finish, if two jobs of one workload returned different rows, whichever the
format or storage, or if a result holds a NULL, as no column a query reads is without values. The
DOUBLE sums of the taxi queries are compared to a relative 1e-9, as the order splits are read in
varies. With RESULTS_TSV, writes the median time of the measured jobs of each workload to it, in the
columns bench-common.sh's benchmarks write, and prints them with their range, the TaskManagers' CPU
time and the MiB read from S3. The bytes read from S3 go to META_TSV as well.
"""
import bisect
import collections
import json
import pathlib
import re
import statistics
import sys

RULE = re.compile(r"\+(-+\+)+$")   # the first of a table follows the echoed query on its line
NUMBER = re.compile(r"^-?\d+(\.\d+)?(E-?\d+)?$")
DOUBLE_SUMS = ("full", "window", "location")
run = pathlib.Path(sys.argv[1])


def result_tables(text):
    """The rows of each result the SQL client printed, in order."""
    tables, rows, rules = [], [], 0
    for line in text.splitlines():
        if RULE.search(line.rstrip()):
            rules += 1
            if rules == 3:
                tables.append(rows)
                rows, rules = [], 0
        elif line.startswith("|") and rules == 2:
            rows.append([cell.strip() for cell in line.strip("|\n ").split("|")])
    return tables


def same(a, b, inexact):
    if a == b:
        return True
    return bool(inexact and "." in a + b and NUMBER.match(a) and NUMBER.match(b)
                and abs(float(a) - float(b)) <= 1e-9 * abs(float(a)))


def agree(left, right, inexact):
    return len(left) == len(right) and all(
        len(x) == len(y) and all(same(a, b, inexact) for a, b in zip(x, y)) for x, y in zip(left, right))


def used(samples, start, end, column):
    """The growth of a sampled counter from the last sample before start to the first after end."""
    times = [s[0] for s in samples]
    first = max(bisect.bisect_right(times, start) - 1, 0)
    last = min(bisect.bisect_left(times, end), len(samples) - 1)
    return samples[last][column] - samples[first][column]


measured = collections.defaultdict(list)
reference, problems = {}, []
for jobs_file in sorted(run.glob("*.json")):
    session = jobs_file.stem
    storage, contender = session.split("-", 2)[1:]
    jobs = sorted(json.loads(jobs_file.read_text())["jobs"], key=lambda j: j["start-time"])
    tables = result_tables(jobs_file.with_suffix(".out").read_text())
    expected = jobs_file.with_suffix(".sql").read_text().count("pipeline.name")
    if len(jobs) != expected or len(tables) != expected:
        problems.append(f"{session}: {expected} queries, {len(jobs)} jobs, {len(tables)} results; see {session}.out")
        continue
    samples = [tuple(map(int, line.split(","))) for line in jobs_file.with_suffix(".csv").read_text().splitlines()
               if line.count(",") == 2]
    for job, table in zip(jobs, tables):
        workload, phase, _ = job["name"].split("/")
        if job["state"] != "FINISHED":
            problems.append(f"{session} {job['name']}: {job['state']}")
        first = reference.setdefault(workload, (session, table))
        if not table or any("<NULL>" in row for row in table):
            problems.append(f"{workload}: {session} returned {table}, with nothing read for a column")
        if not agree(first[1], table, workload in DOUBLE_SUMS):
            problems.append(f"{workload}: {session} returned {table}, {first[0]} {first[1]}")
        if phase == "run":
            start, end = job["start-time"], job["end-time"]
            measured[storage, workload, contender].append(
                (job["duration"], used(samples, start, end, 1), used(samples, start, end, 2)))
if not reference and not problems:
    problems.append(f"no jobs in {run}")
if problems:
    sys.exit("The run failed:\n" + "\n".join(problems))
formats = {contender for _, _, contender in measured}
print(f"All results agree: {', '.join(reference)}" + ("" if len(formats) > 1 else f" ({formats.pop()} alone)"))
if len(sys.argv) < 3:
    sys.exit()

order = list(reference)
print("\nMedian time of a job (range), and CPU time of the TaskManagers, ms")
print(f"{'workload':<12} {'format':<18} {'job time':>20} {'vs parquet':>11} {'CPU time':>9} {'S3 MiB':>7}")
with open(sys.argv[2], "w") as tsv, open(sys.argv[3], "w") as meta:
    tsv.write("pass\tbenchmark\tcontender\tms_per_op\tm_rows_per_s\tmb_per_s\n")
    for (storage, workload, contender), values in sorted(
            measured.items(), key=lambda m: (m[0][0], order.index(m[0][1]), "hardwood" in m[0][2])):
        label = workload if storage == "local" else f"{storage}:{workload}"
        times, cpus, read = zip(*values)
        median = statistics.median(times)
        base = measured.get((storage, workload, "parquet"))
        ratio = f"{statistics.median(v[0] for v in base) / median:.2f}x" if base else ""
        fetched = ""
        if storage == "s3":
            fetched = f"{statistics.median(read) / 2**20:.1f}"
            meta.write(f"bytes.{contender}[{label}]\t{statistics.median(read):.0f}\n")
        print(f"{label:<12} {contender:<18} {f'{median:.0f} ({min(times)}-{max(times)})':>20} {ratio:>11} "
              f"{statistics.median(cpus):>9.0f} {fetched:>7}")
        tsv.write(f"unpinned\tFlinkSql\t{contender}[{label}]\t{median:.1f}\t-\t-\n")
