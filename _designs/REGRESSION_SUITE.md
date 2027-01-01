# Regression suite

Describes how the suite measures Hardwood versions against each other: how a benchmark builds
against any version, how a contender is measured and judged settled, how a run's results are
recorded into a history, and how the nightly job on each machine that runs it finds and
reports regressions in that history.

Related documents:

- [Benchmark workload coverage](BENCHMARK_WORKLOAD_COVERAGE.md): the benchmarks, the
  contenders the regression presets time and the path each covers alone.
- [README](../README.md#comparing-versions): running the profiles and what a run writes;
  `nightly.sh --help` gives the nightly job's options, backfilling among them.
- [Benchmark reference](../BENCHMARKS.md): each benchmark's workload, contenders and gate.
- [Version adapters](../src/compat/README.md): the API concerns that differ between Hardwood
  versions and how to add one.
- [hardwood-benchmark-results](https://github.com/hardwood-hq/hardwood-benchmark-results#readme):
  the layout and columns of the recorded history.
- [The benchmark boxes' runbook](https://github.com/gunnarmorling/cloud-boxes/blob/master/homelab/03_benchmark.md#nightly-regression-run):
  the machines that run the nightly job ([n300](https://github.com/gunnarmorling/cloud-boxes/blob/master/n300/README.md),
  [ryzen-9950x](https://github.com/gunnarmorling/cloud-boxes/blob/master/ryzen-9950x/README.md)), their clock pin and the
  timer that starts the job.

## Goals

- **Steady-state numbers.** A contender is measured after it settles, in several JVMs; one that
  is still warming during measurement is called "not settled" and gets no verdict. The suite
  measures steady state only: the warm-up of a fresh JVM, which short-lived uses run inside, is
  not measured.
- **Two profiles.** `quick`, for development, runs in under 10 minutes on the N300 and compares
  the version under test with the latest nightly results of the same machine, or, on a machine
  without nightly runs, with a baseline version run beside it. `nightly` runs every contender in
  up to 60 minutes per version and is recorded into the history.
- **Hardwood against itself.** A preset times Hardwood's contenders only. The publication
  benchmarks keep their inputs and settings: what the regression runs change lives in the
  `--regression` presets and `run-regression.sh`, and no benchmark class takes an input only
  for them.
- **Every contender earns its place.** Each contender covers a code path no other covers; the
  coverage document lists them and marks those the `quick` profile times.
- **Few options.** `run-regression.sh` takes a profile and the versions, and a few options
  that narrow or repeat a run; the preset fixes everything else, so runs taken at any time are
  alike.

## Components

Four parts, each with one job; all of them run on the machine that measures.

```mermaid
flowchart LR
  R["run-regression.sh<br/>measures"] -->|raw output| C["record-results.py<br/>records"]
  C -->|series, runs, otava.yaml| H[("hardwood-benchmark-results")]
  H -->|series| O["Apache Otava<br/>finds change points"]
  O -->|change points| N["nightly.py<br/>classifies, reports"]
  N -->|changes, reports, page| H
  N -->|new regression, failing night| I["issue on hardwood"]
```

| Part | Reads | Writes |
|---|---|---|
| `run-regression.sh` | a profile, one or more Hardwood versions | a run's raw output, outside the results: per script the timings and `RegressionProfiler`'s per-iteration metrics, `manifest.json` describing machine and JVM, `tables.md`, `not-run.txt` |
| `charts/record-results.py` | one version's raw output | in the machine's directory of the results: one row per contender into that contender's series, a copy of the raw output under `runs/`, `epochs/`, `machine-epochs/`, and `otava.yaml` regenerated from the series |
| Apache Otava | `otava.yaml` and the series | nothing; it prints the change points it finds |
| `charts/nightly.py` | Otava's change points, the series, side-by-side runs | in the machine's directory: `changes.json`, `nights.csv`, `reports/`, `history.json`; at the root, the page (`index.html`, `machines.json`); an issue on Hardwood per new regression, and one per machine while its nights fail |

`nightly.sh` drives all four once a night and works through a queue of backfills after; a
backfill runs the first two and regenerates the page, and a batch of backfills is analysed once
it is done.

## Runs, series and epochs

A **run** is one invocation of `run-regression.sh` for one version: what it measured, on
one machine, at one time. A **series** is the history of one contender: one row for each run
that measured it, with the measured commit's time, the commit, the version, the run, the
verdict and the metrics. A run adds a row to every series it measured and nothing to the
others, so a run that skips a script or a contender leaves those series a row shorter and
affects no other.

A series is identified by its contender, its **epoch** and its **machine epoch**
(`series/<machine epoch>/<Benchmark>/<contender>@<epoch>.csv`), and no series mixes two of
either:

- A contender's epoch hashes what it measures: its script's preset, the iteration counts
  every preset shares, the warmup its script gives it alone if any, its benchmark method's source and the benchmarks' own code the method
  reaches, its parameters and the files it reads, each by name and size to three significant
  figures. The reached code (`charts/benchcode.py`) is every method the method calls by name,
  in its own class or another (`Scans.hardwoodFiltered(...)`); every field and constant it
  uses, with each assignment to it, `@Setup` methods' included; the types nested in a class it
  names; and the whole source of any other benchmarks class it names otherwise; each followed
  in turn and hashed without comments, whitespace or imports. A change to a helper therefore
  starts the epochs of the contenders that reach it, and setup or checking code reached through
  a field counts as reached, which errs towards a new epoch. Java is read with patterns rather
  than parsed, so a reference the patterns miss leaves an epoch as it would be without it.
  Left out are the version adapters under `src/compat`, which one a run compiles depending on
  the Hardwood version, so that they differ between the rows of one series by design, and the
  classes that make fixtures (`*Generator`, `*Downloader`) or write reports (`BenchReport`),
  since the fixture's name and size stand for the data. Each run's manifest records the
  benchmarks commit it ran, `+` marking local changes. A benchmark declares those files in its
  meta sidecar (`BenchReport.fixture`), once for all its contenders and again for each
  contender that reads other files, and recording fails for a contender with none declared.
  A contender whose input is generated in memory declares none. The size is
  rounded because the version that writes a generated fixture leaves its name in the file's
  metadata, which changes the size by a few hundred bytes without changing the data.
  A benchmark that talks to the emulated S3 endpoint declares that endpoint in its meta
  sidecar (`endpoint`), and each of its contenders hashes it: the servers behind the port and
  their versions, the number of cores they are pinned to, and the latency and bandwidth the
  endpoint applies. The endpoint runs outside the
  benchmark's JVM, so none of the benchmark's code changes when it does.
- A machine epoch hashes the machine and JVM a run's manifest describes: CPU, core count,
  microcode, the JDK build, the JVM's heap and collector flags, governor, clock and turbo
  (Intel's `no_turbo`, or the boost switch of the other drivers).
  The kernel is recorded but not hashed: a distribution ships one every few weeks, and series
  that restarted with each would rarely hold enough rows to analyse. A step a kernel causes
  shows as a change point at a commit where Hardwood did not change, and the side-by-side run,
  which runs both commits on one kernel, does not reproduce it.

A new hash starts a new series and leaves the old one as it is. When the key itself changes,
recording first hashes every existing machine epoch again and moves its series to the new
key, merging rows where two old epochs map to one, so a change to the key keeps the rows. A
field added to the key is hashed only on the machines that have it, so the epochs of the others
keep their hash and nothing moves.

A row's time is the measured commit's, not the run's, and a series is kept in that order:
Otava reads rows in file order, and a version backfilled after newer ones must land before
them. A row whose contender did not settle, or whose forks disagree, goes to the series'
`.unsettled.csv` twin, which Otava does not read.

## Building against any version

`--hardwood-version V` sets the `hardwood.version` pom property of the build, so a run
measures any released or locally installed `hardwood-core`. A script compiles the shared
classes in `dev.hardwood.benchmarks` and its own package (`BENCH_PACKAGE`) into
`target/build/<version>_<package>`, reused until a source, the pom or the resolved
`hardwood-core` jar is newer.

Every benchmark builds against every Hardwood version from 1.0.0.Final on. Where the API
differs between versions, a benchmark calls an adapter in `dev.hardwood.benchmarks.compat`,
of which `src/compat` holds one implementation per API form. Before compiling, the build tries
each form against the requested version with `javac` and takes the first that compiles, so
the choice follows the API the version has, also for a snapshot, whose version string says
nothing about it. An adapter on a timed path delegates directly, and the JIT inlines it.

A feature an older version lacks carries the first release that has it. A script that needs
it (its package's `REQUIRES`) does not build on an older version and says it is not
supported; a benchmark that can run without some of its contenders or parameter values
leaves those out and says so (`Features`), in its timed run and its gate alike. Where no form
compiles against a version that should have the feature, the build stops: a missing adapter
is a defect, never a skip.

## Measurement

**The preset.** `--regression` fixes a run's whole configuration, so that runs taken at any
time are alike: each script's reduced sizes and contender subset, its warmup, the measurement
iterations and forks every preset shares, a fixed heap and collector in every benchmark JVM,
`RegressionProfiler` in every fork, and one pass on all cores. A script's warmup is as long as
its contenders took to settle on a 1.50 GHz Intel N300, the slowest machine the suite runs on;
being time-based, it covers more operations on a faster one. A contender that takes longer
than the rest of its script gets a warmup of its own (`BENCH_REGRESSION_WARMUP_FOR`), so the
others are not warmed up for it: `BenchReport.run` times each such contender in a JMH run of
its own, in the same JVM as the rest. That warmup is part of the contender's epoch, and of no
other contender's. Pinned to one core, the JIT, the
collector and the reader's workers would share the core and a contender would settle far
later, so a preset runs on all cores. Passing a flag the preset sets is an error. A preset
times Hardwood's contenders only: the suite compares Hardwood with itself.

**Forks.** Each contender runs in several forks, so a JIT decision that differs between JVMs
shows instead of being averaged away, and the noise band of a comparison comes from the
forks' means. The `quick` profile runs one fork: each contender is measured as the preset
measures it, warmup included, but a JIT decision that differs between JVMs goes unseen. A
contender's series is keyed on the forks the preset names, not on those a run took, so a quick
run compares with the nightly series.

**What a fork records.** `RegressionProfiler`, a JMH profiler of the suite's own, appends one
line per iteration, warmup and measurement, to the run's `bench-metrics-<Benchmark>.jsonl`:
the score; the process's CPU time per operation, with the JIT compiler's and the collector's
apart; the bytes allocated per operation by every thread (`getTotalThreadAllocatedBytes`, so
threads that have ended count); and the heap-after-collection peak, the most heap in use
right after a collection during the iteration, which is empty when no collection ran; and the
caller time, the CPU time per operation of JMH's worker threads, which call the benchmark
method. Wall time
alone hides more work spread over more cores, and memory held longer than it should be; the
fixed heap makes the heap-after-collection peak measured alike from run to run. That peak is live
data plus objects promoted and not yet reclaimed, so it depends on how often collections run
and when the old generation was last cleared: where an iteration sees one or two collections,
runs of one commit can differ in it by as much as 40 %. A step in it that the GC time per
operation moves with is a change in what survives a young collection. Hardwood decodes on its
pool while the caller consumes, so a caller time close to the wall time means the caller never waits
on the pool: wall time then misses a decode change smaller than the caller's slack, and only
the process's CPU time shows it. The caller time counts all work on the caller's thread alike,
the benchmark's own loop and Hardwood's row path, and a busy wait as well. The series record it
(`caller_ms`, empty in rows from before it was recorded).

**Settled, bimodal** (`charts/settling.py`). A contender is "not settled" when its measurement
iterations are faster than the end of its warmup by more than a threshold and more than the
noise between successive iterations, in the median fork, and faster in most forks: its warmup
ended before steady state. It is "bimodal" when its forks' means split into groups further
apart than a share of their median and several times the spread within a fork: the JVMs took
different JIT decisions. Either verdict replaces faster or slower, and a row with either goes
to the unsettled twin of its series.

**Gates.** Before a script is timed, its gate checks that its contenders agree, against the
last version of the run, unless a gate already passed for the hash of the script's sources:
the script, what every script shares, and the packages of the benchmarks it runs. The hash
covers the files git tracks, at their working-tree contents, so a checkout with untracked
leftovers hashes as a clean clone of the same commit does. Passed
gates are kept under `~/.cache/hardwood-benchmarks/gates`. Fixtures are generated or
downloaded by those sources, so the hash covers them; a change in Hardwood alone runs no gate
again, since Hardwood's own tests cover its results. A script whose gate fails is not timed.

## The regression run

`run-regression.sh [--profile quick|nightly|smoke] V1 [V2 ...]` runs a profile's scripts
under `--regression`, one benchmark at a time over all its rounds, with the versions
interleaved within each round, so drift on the machine spreads over every version and each
benchmark's table is in before the next starts. `quick` times the contenders the coverage
document marks for it (with `--only`, those of the scripts named, all of a script's where it
marks none) in one fork and without gates, which the nightly run keeps for the same sources,
so that it takes minutes; `nightly` times all of them, and `smoke` all of them once, without
warmup, to check what each version runs. It starts the emulated S3 endpoint once for the whole run when
`run-s3.sh` is among the scripts, and records the machine and JVM in `manifest.json`.

With one version a run ends in tables, which `charts/version-table.py` writes. With several it also writes `verdict.txt`, comparing
the first version with the last; `not-run.txt` gives the
reason for every benchmark a version could not run. A benchmark class belongs to one script,
since its meta sidecar holds the fixture a contender's series is keyed on; a run in which two
scripts write the same class's results fails. `run-nested-columns.sh` therefore times
`NestedColumnScanBenchmark`, which reads the Overture file as `run-nested.sh`'s column readers
do, under a preset of its own.

**Hardwood's own build.** `run-build.sh` times `./mvnw verify -DsplitCoreTests`, integration tests
included, on a checkout of the commit a version was built from, and writes the files a benchmark
writes, so that recording, side-by-side runs and backfills take it as one more contender,
`HardwoodBuild.verify`. No profile holds it: it runs with `--build` or named in `--only`, on
machines with a container runtime for the tests, and has no gate, since a wrong build fails.

- One build that is not recorded fills the caches; three timed ones follow, each a fork of one
  measurement. Every build starts without build output, removed before the clock starts. Kept from
  build to build are the import sorter's cache, as a developer's checkout keeps it, and the clone of
  parquet-testing the tests make, so that no timed build waits for GitHub. The emulated S3 endpoint
  is stopped before the builds. Nothing is kept from one
  commit to the next: a build can fail on files a later commit left.
- It records wall time, the CPU time of Maven and the processes it waited for (test JVMs, not
  containers) and the number of tests, by the totals Surefire and Failsafe print; the report files
  leave out what runs in a second execution. The number of tests is charted, not analysed:
  it tells a step from more tests from one from slower tests.
- Its epoch hashes the script's preset alone, Maven's arguments and the number of builds. Hardwood's
  tests and build files are what the series follows, so a change to them starts no epoch.
- A fork of one measurement has no spread within it, so a build is never "bimodal": one slow build
  of three leaves the median where it was.
- A build that fails or takes longer than its limit is listed in `not-run.txt` and records no row;
  the run's benchmarks are recorded as usual.

**The comparator.** `charts/compare-runs.py BASE NEW` prints per contender the base time, the
new time, the delta and a verdict, calling a delta only when it clears a noise band: from the
forks' means where both sides have forks, from the spread of repeated runs where both have
those, and a fixed threshold otherwise, and it says which. A differing machine, JVM, dataset
key or preset, or two snapshots of one Hardwood build, draws a warning before any number.
`--control REGEX` marks pinned contenders, whose moves are reported as drift, never as a
regression.

**Against the history.** `charts/against-history.py OUT VERSION --results DIR` compares one
run with the latest nightly results of the same machine: per contender, the latest settled
value of the series the run would be recorded into (same contender, epoch and machine epoch),
the commit it measured, the run's value and the delta, for wall time, CPU, allocation or the
heap-after-collection peak. It summarises the run as recording does (`record-results.py`'s
`summarise`), so the series it compares with is the one recording would extend. The latest
nightly value is a single row, so a delta is called worse or better only beyond a fixed band: a
hint, not a verdict. A call on the heap-after-collection peak means something only where the GC
time moves with it. A contender whose definition differs from the nightly one has no series to
compare with, and says so. The run's manifest names the machine, whose directory of the results
holds the history compared with. Hardwood's `hardwood-quick-vs-nightly` skill runs the `quick` profile for
a branch on a machine that runs the nightly job and shows this table.

**The version chart.** `charts/make-version-chart.py`, run by hand, charts each Hardwood
contender across any number of snapshots in the order given, labelled with the version, and
the commit for a snapshot build. A version that could not run a contender is drawn as missing.

## Change points

**Analysis.** Each night, after recording, `nightly.py` runs Otava over every settled series of
the machine epoch, on wall time, CPU and allocation; the caller time and the
heap-after-collection peak are recorded and charted, not analysed. Otava alone decides what
changed: it runs once per metric, with a minimum change of its own for each (`MAGNITUDES`),
since CPU time carries the JIT's and moves more night to night than wall time, and allocation
hardly moves at all. Hardwood's build has metrics and minimum changes of its own, wall and CPU
time (`charts/buildtime.py`). The CPU time of the S3 reads has a larger minimum
change (`BENCHMARK_MAGNITUDES`): a measured second holds only a few of them, so a single JIT
compile moves it. A smaller change of that CPU time goes unreported unless wall time or
allocation moves with it. Otava fits each series' whole history each time, so it returns every
change point, old ones included, and one may shift by a row or two as rows arrive.
`changes.json` keeps each finding under a stable ID and updates its status after analysis:

| Status | Meaning |
|---|---|
| `regression` | worse, at a commit a night measured as its own (`nights.csv`), or a step that already has an issue; an issue is opened |
| `history` | worse, at a commit only a backfill measured; alerts no one |
| `improvement` | better |
| `superseded` | Otava no longer finds this step in the series. Its record remains available in `changes.json`. |
| `unstable` | the contender's rows were "not settled" or "bimodal" for the last `UNSTABLE_NIGHTS` nights in a row; an issue is opened, which names the verdict, or says "unstable" when the nights differ |

Where wall time moved, its direction decides between regression and improvement: a CPU or
allocation increase that buys a faster operation is an improvement, listed with the metrics
that rose. Without a wall-time change, any metric that rose makes a regression. A regression
counts however many rows Otava needed to see it: a step that shows only after a
week of nights opens its issue then.

A contender whose rows stop settling leaves Otava's view, since only settled rows reach it, so
a regression in it would go unseen. That is a change point of its own: when the latest nights'
rows of a series have all not settled for `UNSTABLE_NIGHTS` nights, `changes.json` gets an
`unstable` entry keyed by the first of those nights, once per such run of nights; a superseded
epoch's series ends before the latest night and is left out. Its issue, the report and the
contender's badge on the page call it by the verdict of those nights, "bimodal" or "not settled",
and "unstable" when the nights differ. The issue explains that verdict, lists each night's forks and names the commits since the
last night without a verdict. A bimodal contender can be older than those commits: a night whose
few forks fall into one group gets no verdict.

**Side by side.** The commit before and the commit after of each new regression run again,
interleaved over two rounds, in `run-regression.sh`'s several-version mode, limited to the
change point's script, while the night has time. What they measure, each flagged metric's
change between the two medians and every fork's value, goes into the change point and its
issue as evidence: a change that does not show side by side may come from the machine rather
than the code. It decides nothing. A false alarm this lets through, typically one outlying
night at the newest row of a series, shows in its issue as a step in the history that the
side-by-side run does not reproduce, and is closed by hand.

**Alerts.** Every issue the job opens on `hardwood-hq/hardwood` carries the labels `performance`
and `nightly-regression`, the second of which no issue opened by hand gets. A new regression
opens one, also labelled `bug`, naming the series, the commit range and each metric's change in the
history and side by side, with a link to the night's report. `changes.json` records the
issue, so it is opened once; one that could not be opened is opened by the next night. With
alerts off, each night marks what it found as found with alerts off, so turning them on opens no
backlog. A night that records nothing, whose analysis fails or whose issues cannot be opened
exits 1 or alerts, and keeps one issue per machine, "Nightly regression job failing on <machine>",
open: the first such night opens it, each further one comments, and the next good night closes
it. So does a night whose push fails three times, as the next night starts from the results'
`origin/main` and its commit is lost.

The change points of Hardwood's build open no issue (`MUTED`): they are marked as found with
alerts off, and show in the report and on the page.

**Matching.** Otava fits each series' whole history each night, and backfilled rows land
between existing ones, so a change point it finds again may sit a few rows from where it was
first found. Within a series and direction, the same commit pair keeps its ID even if a
different metric crosses its threshold. A shifted step must share a metric that moved in
the same direction. Active findings can move within the previous commit range widened by
`SHIFT_ROWS`. A superseded finding can return inside its last recorded range. If a step splits, prefer the candidate with the closest percentage changes
across the metrics, counting an absent change as zero. Row distance breaks ties. Each finding can match once per analysis.
Its commit pair, metrics and status follow the latest result, except that a finding with an issue
(opened or muted) stays a regression. Its discovery date, ID and issue link stay with it. A
side-by-side measurement is dropped once the finding's commit pair changes.
A full result for each requested series and metric is required before findings are revised.
Superseded findings are omitted from the dashboard and from new reports and alerts.

## The nightly job

`nightly.sh` runs from a systemd timer on each machine that measures. It keeps its clones of
Hardwood, the benchmarks and the results under `~/nightly`, brings the benchmarks to
`origin/main` first, and runs a copy of itself, since bash reads a script while running it.

**Machines.** Each machine has a name, in `/etc/hardwood-benchmarks/machine` or
`$BENCH_MACHINE_NAME`, which each run's manifest records; not the host name, which on a DHCP network
may hold the machine's address. The name is the machine's directory in the results, which
holds everything it records: its series, epochs, machine epochs, runs, nights, change points,
reports, `otava.yaml` and `history.json`. Every path inside is relative to that directory, and
every step but the page's entry runs on it alone, so a night analyses only its own machine's
series, and "a commit a night measured" means a night of that machine. No two machines write
the same file, except the page at the root: `index.html` and `machines.json`, the list of
directories with a `history.json`. That list keeps the order it has, which the page lists
the machines in and opens on the first of; a machine new to it goes after them, by name, so
the order is set by editing `machines.json` in the results. Pushing rebases on what other
machines pushed since, and writes the page again from the merged tree, so a conflict there resolves itself; a conflict
anywhere else would mean two jobs share a name, and fails the push. A machine epoch is still
its hardware and JVM, so a JDK update starts new series within the machine's directory.

**The box to itself.** A night holds a lock (`~/nightly/lock`), which on a cloud-boxes machine is
also the lease every other measurement holds, and starts only when no JVM runs
and no one else pinned the clock: `profiling-setup` holds no state, and the clock has its
unpinned cap with boost on. With `profiling-setup` installed (cloud-boxes' `bench_host`
role) it pins the clock and restores it at the end, and a pin that fails skips the night;
without, it measures on the clock as it is and logs the governor and frequency, which the machine
epoch records, so a pinned and an unpinned run never share a series. While it
measures, a watcher looks for JVMs outside the job's control group; one voids the night, which
records nothing. The integration tests of Hardwood's build start S3Proxy in a Podman container,
which has a control group of its own: while `run-build.sh` builds, and only then, a JVM in a
container is let pass. The script waits for the containers to be gone after each build, and removes
those Testcontainers' reaper left, so none runs beside a benchmark or into the next night. A JVM that has ended before the watcher reads it is skipped, since the job's
own forks and builds end all the time. A skipped or void night still writes a report saying
why. These checks are what keeps a disturbed night out of the history; no pinned reference
version is measured alongside.

**A night.** The job builds `origin/main` as a snapshot (`<version>-main<sha>-SNAPSHOT`),
runs the nightly profile, and with `--build` Hardwood's own build after it, records the run, analyses, runs the new regressions side by side
while time remains, writes the night's report and the page, and pushes to the results
repository's `main`. Then it opens the issues of new regressions and closes a failing-night
issue, unless it runs with `--no-alert`. The report lists every change point found that
night, history and improvements included.

**The queue.** `~/nightly/queue` holds backfills, one per line: a release version or a
commit, and the scripts to run. After the night's own work the job takes items from it while
it is within its window; an item that starts runs to completion, and the rest wait for the
next night. When a contender is new or its machine epoch starts, the night queues every
release the history page marks, from 1.0.0.Final, the oldest the benchmarks build against, and
the previous night's commit for the scripts concerned, so that every
series holds every release. A new epoch of a contender whose machine epoch already holds an
earlier one is not backfilled: the earlier epoch covers those commits, and the history page
draws both epochs in one chart, where backfilled rows would lay a sparser second line over the
earlier one's range. `--backfill` works through the queue at once, without measuring a
night. Once a batch of backfills is in, the job runs the analysis over every machine epoch of the machine:
once, not after each backfill, since Otava fits whatever rows a series has, and a series half
way through a batch shows steps the rest of it fills in. It records no night and runs nothing
side by side; a regression it finds at a night's commit (backfilled rows can move Otava's fit)
is run side by side by the next night, which takes every regression not alerted yet that has no
side-by-side run, and its failure fails the run.
A backfill records a contender only where its series holds no settled row of the commit yet: a
script backfilled for one new contender runs its other contenders too, and they would otherwise
get a second row for a commit they already hold. A commit whose row did not settle can be
backfilled again. A night's own run of a commit already recorded adds
its row, since measuring the same commit night after night is how calibration reads the noise.

**The report and the page.** A machine's `reports/<date>.md` lists what the night measured, each
contender's metrics against the median of its series' last five nights (each night's latest run;
backfills do not count) and its caller share (caller
time against wall time, marked from 0.8, where wall time misses decode changes), what did not
run, and the change points found that night. `index.html` reads `machines.json` and each machine's `history.json`, and charts every
series of a machine epoch, picked by machine and epoch: per contender its wall time, CPU, allocation, heap-after-collection
peak and caller share against commit time (Hardwood's build, with its number of tests, in a section of its own above the benchmarks), unsettled rows hollow and off the line, an unstable contender marked, each run's
forks as a whisker on wall time, change points marked, each linking to its issue or, without one, to its commits on GitHub, releases marked at the commit of the
measured line each was cut from, whether or not they were measured (one whose fork point lies within a day of an earlier release's, such as a maintenance release, marks nothing of its own and is left out), and the newest epochs each in
its own colour, superseded ones faded. The charts open on the last 60 days of commits, where the nights are, and show the last 7 or 30 days or every row on
request. Dragging across a chart narrows every chart to that time range,
each y axis fitted to the values in it but spanning at least 10 % of its midpoint, so noise does not fill the plot, and a bar beside it from the lowest point in view to the highest, labelled with how much higher the highest is. A sticky bar holds the machine and the zoom; a panel above
the charts shows the picked machine's latest nightly run: what it measured and in how long, or why it recorded nothing,
the change points it found, each numbered and linked to its contender's charts, with the dates of the commits they lie at (often ones measured nights before), and a bar per nightly run of its measuring and gate time, per script on hover (backfills, whose time depends
on the version and the scripts they ran, are left out); a point links to the
report of the night that measured it, or to the tables of any other run, both as GitHub renders them.

**Credentials.** Pushing uses a token for the results repository alone, and opening issues one
for issues on Hardwood alone, each in its own file under `~/nightly`, since a fine-grained
token grants its permissions on every repository it covers.
