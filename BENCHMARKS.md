# Benchmark reference

Lists every benchmark: what it reads, its contenders, what its gate checks, what it needs
and the charts it draws. Each script's `--help` lists its flags, its measure recipe and its
regression preset.

Related documents:

- [README](README.md): running a benchmark, comparing versions, publication runs, profiling.
- [Benchmark workload coverage](_designs/BENCHMARK_WORKLOAD_COVERAGE.md): the suite's plan,
  the regression contenders and the path each covers alone.
- [Regression suite](_designs/REGRESSION_SUITE.md): how versions are measured against each
  other.

| Script | Kind | Measures |
| --- | --- | --- |
| [`run-flat.sh`](#flat-full-scan--run-flatsh) | published | Full-scan decode throughput, every column of NYC taxi |
| [`run-filter.sh`](#filtered-scan--run-filtersh) | published | What page-level filtering saves on a selective predicate, and costs when every row matches |
| [`run-bloom.sh`](#bloom-filter-point-lookup--run-bloomsh) | published | What a bloom filter saves where only it can rule out row groups |
| [`run-nested.sh`](#nested-scan--run-nestedsh) | published | Record assembly of structs, lists and maps (Overture Maps places) |
| [`run-fixedlist.sh`](#fixed-size-list-scan--run-fixedlistsh) | published | How close the fixed-size-list fast path comes to flat-column speed |
| [`run-nested-columns.sh`](#nested-column-readers--run-nested-columnssh) | regression-only | Nested decoding over the whole Overture file |
| [`run-narrow.sh`](#narrow-projection-scan--run-narrowsh) | regression-only | A long read of three columns keeping the decode pool busy |
| [`run-wide.sh`](#wide-schema-scan--run-widesh) | regression-only | Per-column work a read repeats on every batch, multiplied by 10,000 columns |
| [`run-window.sh`](#time-window--run-windowsh) | regression-only | Row groups before a time window skipped, fully matching ones not filtered row by row |
| [`run-scattered.sh`](#scattered-filter--run-scatteredsh) | regression-only | A filter over three columns whose few matches lie in every page |
| [`run-dictfilter.sh`](#dictionary-filter--run-dictfiltersh) | regression-only | A string `IN` predicate decided once per dictionary entry |
| [`run-binary.sh`](#plain-binary-scan--run-binarysh) | regression-only | `PLAIN` string bytes from page to batch |
| [`run-mixed.sh`](#mixed-read--run-mixedsh) | regression-only | A top-level column beside a struct's leaf or a list, by row and by column, filtered and not |
| [`run-nullable.sh`](#nullable-scan--run-nullablesh) | regression-only | Fixed-width values of pages whose nulls fall at random rows |
| [`run-encodings.sh`](#floating-point-encodings--run-encodingssh) | regression-only | Read and write time of each `DOUBLE` encoding beside its size |
| [`run-1brc.sh`](#1brc-over-parquet--run-1brcsh) | regression-only | A scan whose consumer works per row, one thread and one per split |
| [`run-write.sh`](#writes--run-writesh) | regression-only | Encode throughput and compressed size |
| [`run-s3.sh`](#s3-reads--run-s3sh) | regression-only | Remote reads fetching only what they need, in few requests |
| [`run-s3-write.sh`](#s3-writes--run-s3-writesh) | mixed-use | What writing to S3 costs beside the encode alone |
| [`run-iceberg.sh`](#iceberg-table-scans--run-icebergsh) | mixed-use | Iceberg tables read into records through `IcebergGenerics` and `HardwoodGenerics` |
| [`run-flink.sh`](#flink-sql-queries--run-flinksh) | mixed-use | Flink SQL queries on a cluster through Flink's `parquet` and `hardwood-parquet`, from disk and from S3 |
| [`run-1brc-engines.sh`](#1brc-across-engines--run-1brc-enginessh) | engine comparison | Hardwood's fastest 1BRC configuration against other engines, process start to result |

## Kinds

- **Published:** backs a post. Its definition is fixed once a post cites it, the cited runs
  are archived under [`publications/`](publications/README.md), and it has chart generators
  of its own.
- **Regression-only:** witnesses one scenario, times Hardwood alone over a fixture of one
  size, and changes or goes with the code it witnesses.
- **Mixed-use:** times Hardwood beside other engines without backing a post.
- **Engine comparison:** times whole programs with hyperfine rather than methods with JMH,
  so engines outside the JVM take part. Never part of a regression run.

Every JMH benchmark but `run-iceberg.sh`, whatever its kind, has a `--regression` preset and serves
[version comparison](README.md#comparing-versions).

## Flat full scan — `run-flat.sh`

Reads every column of the monthly NYC Yellow Taxi files, folding each into a per-file
checksum, through two API pairs:

- **Columnar:** Hardwood's column reader against parquet-java's low-level column API, with
  Arrow Dataset (Arrow C++ over JNI) as a cross-engine reference.
- **Record:** Hardwood's row reader against `AvroParquetReader`, each by name
  (`getDouble("fare_amount")`) and by index. An `AvroParquetReader` `SpecificRecord`
  contender confirms the gap is not a `GenericRecord` artifact.
- **Drain:** `columnarDrain` fetches the same column readers' batches without folding them,
  timing Hardwood with almost no consumer work; it runs only in the regression preset.
  Its gate checks that it fetched one value per column and row.

Reads are specific to the 2025 TLC schema (20 columns), so `--start`/`--end` must stay within
the 2025 layout; another schema fails the gate. `--data-dir` (or `-Ddata.dir`) relocates the
download cache. `--batch-size` overrides the Hardwood column reader's batch size.

**Charts** (`make-flat-chart.py`): `flat_chart1_columnar.svg` and `flat_chart2_record.svg`,
throughput in M rows/s. Arrow Dataset and `SpecificRecord` are gated but not plotted.

## Filtered scan — `run-filter.sh`

A generated, time-clustered event file (column index, no bloom filters) read with
`event_time < T`, projecting `amount`: Hardwood's filtered column and row readers against
parquet-java's column API over `readNextFilteredRowGroup()`. Two selectivities: `selective`
(5 % of rows) and `matchAll` (the overhead floor). Unfiltered controls read `amount` alone
(both Hardwood readers, parquet-java) and both columns (parquet-java), separating decode
speed from what filtering costs or saves. The file is keyed on `--rows`.

**Charts** (`make-filter-chart.py`): `filtered_chart.svg`, ms/op, the two selectivities on a
broken axis. The row reader and the controls are gated but not plotted.

## Bloom-filter point lookup — `run-bloom.sh`

`key = k` on a generated unique, pseudorandomly ordered 64-bit key, which neither
statistics, the column index nor a dictionary can prune, against a bloom-bearing file and a
statistics-only twin with identical rows. Hardwood and parquet-java each probe both files.
Two probes: `present` matches one row, so the bloom filter keeps one row group; `absent` is
in range everywhere, so it drops every row group.

Both files are written by parquet-java, with `parquet.bloom.filter.max.bytes` raised to
10 MB, since the 1 MB default clamps the filter to ~99.7 % false positives. The default 84M
rows span ~10 row groups, ~2.9 GB for the pair. Hardwood probes the memory-mapped filter in
place, so its numbers depend on the warm page cache these runs use.

**Charts** (`make-bloom-chart.py`): `bloom_chart.svg`, ms/op, per probe the four reader ×
file combinations plus a single-core bar beside each Hardwood bar, which needs the pinned
pass.

## Nested scan — `run-nested.sh`

A full read of the Overture Maps places file (struct / list / map), every leaf of every
record: Hardwood's row reader with typed getters, field positions resolved from the schema
once, Hardwood's row reader through `getValue`, walking the structs, lists and maps it
returns, and Hardwood's column readers over every leaf column, against `AvroParquetReader` by
name and by index. A checksum proves they read identical data.

The download resolves the STAC catalog's latest release and records it in the meta sidecar
as `release`; a file passed with `--file` is recorded as `release unknown`. The catalog
serves only recent releases, so archive the file with a run whose numbers are published.

**Charts** (`make-nested-chart.py`): `nested_record.svg`, throughput in M rows/s, for the
typed row reader and the column readers, each Hardwood all-cores, Hardwood single-core
(needs the pinned pass) and `AvroParquetReader` by index. The footnote gives the schema's
leaf count and the share of compressed bytes in `STRING` columns.

## Nested column readers — `run-nested-columns.sh`

`NestedColumnScanBenchmark`: `hardwoodColumnReaders` over the whole Overture file, read as
`run-nested.sh`'s column readers read it, under a regression preset of its own.
`run-nested.sh`'s preset reads 100,000 rows, enough that the per-row work outweighs opening
the file and waiting for its first batch, and its row readers are bound by their consumer
thread, so they show a change to the row reader's accessors and flyweights but not to nested
decoding; over the whole file the column readers are bound by decoding. Takes
`run-nested.sh`'s flags and file.

## Fixed-size-list scan — `run-fixedlist.sh`

A full scan of a `LIST<float32>` column of fixed-width vectors (embeddings, 3-D points)
across a sweep of vector lengths `k`, through the column and row readers, with the
fixed-size-list fast path on and off. `flatFloor` reads the same values as a plain float
column, and the run prints each reader as a multiple of it. The `k` sweep runs on 32 MB
files, since the speedup (baseline ÷ fast) does not depend on size; the headline points
(`k` = 3 and 768) run on ~512 MB files for absolute throughput.

The generated file is uncompressed and without dictionary by default;
`-Dperf.compression` and `-Dperf.pageVersion=v1` change that. Runs all cores only. The
scripts behind the published post are kept with its runs, under
[`publications/2026-07-22-fixed-size-list/scripts/`](publications/2026-07-22-fixed-size-list/README.md#scripts).

**Charts:** `make-fixedlist-bars-chart.py` → `fixedlist_bars.svg`, throughput at one `k`
with the flat floor as a reference line; `make-fixedlist-chart.py` → `fixedlist_speedup.svg`,
speedup against `k`, one line per reader.

## Narrow-projection scan — `run-narrow.sh`

Reads `passenger_count`, `trip_distance` and `fare_amount` of the NYC Yellow Taxi file of
2016-01, folding their present values into a checksum, through Hardwood's column reader and
row reader. The month is one row group of 10.9M rows, GZIP-compressed, with pages of about
0.7M rows: about 15 pages per column. Three columns give few pages in flight at a time, and
the read is long enough that how far the reader decodes ahead of the batch it hands out sets
its throughput. The gate checks both readers against parquet-java's low-level column API.

## Wide-schema scan — `run-wide.sh`

Reads every column of a generated file of 10,000 required `FLOAT` columns and 2,190 rows
(one time series per column, an hour per row over a quarter): one row group, one page per column
chunk, `BYTE_STREAM_SPLIT` without a dictionary, SNAPPY, 76 MB. Each column is a seeded random
walk rounded to two decimals. `hardwoodColumnar` reads it through the column readers and
`hardwoodRowReaderIndexed` through the row reader by index, both at the default batch size,
folding the values' bits into a checksum. A read takes one batch of every column per step, so
whatever it does per batch and column, or repeats over all columns per batch taken, is
multiplied by the column count: from 1.1.0.Beta1 the default batch holds about 150 rows at this
width, 14 batches per read, while 1.0.0.Final's batch floor of 16,384 rows reads the file in
one batch. The regression preset times `hardwoodColumnar` only: on the
N300 the row reader's time alternates between two levels about 20 % apart from one iteration
to the next, so it does not settle. The gate checks that every chunk is one `BYTE_STREAM_SPLIT`
page without a dictionary, and both readers against parquet-java's low-level column API.

## Time window — `run-window.sh`

`event_time >= T` for the most recent 5, 25 and 75 % of a time-sorted event log (10M rows,
16 MB row groups, SNAPPY), projecting `amount`. Statistics prune the row groups before `T`,
one row group straddles it, and the row groups after it are proven fully matching, so
Hardwood does not read `event_time` in them. Hardwood's column and row readers run filtered
and unfiltered; the gate checks them against parquet-java.

## Scattered filter — `run-scattered.sh`

`SELECT event_time, amount WHERE amount >= 200 AND amount < 475 AND latency_ms < 250 AND
category < 7` over a generated event log (10M rows, 16 MB row groups, SNAPPY), the shape of
TPC-H Q6. The filter columns are uniform random, so about 1.9 % of the rows match and every page
holds some: statistics rule nothing out, every row of the four columns is decoded and tested, and
the kept rows are compacted out of every batch. `latency_ms` and `category` serve the filter alone.
`hardwoodColumns` reads through one `ColumnReaders` and sums both projected columns. The gate
checks the share of matching rows and that the read agrees with parquet-java.

## Dictionary filter — `run-dictfilter.sh`

`url IN (5 values)` over a generated file of 5M rows whose one column, `url`, holds 1,000
distinct URLs of about 40 bytes, every page dictionary-encoded (SNAPPY). The predicate
selects about 0.5 % of the rows. Hardwood's row reader projects `url` and reads each match
with `getString`. The gate checks that every page is dictionary-encoded and that the read
agrees with parquet-java.

## Plain binary scan — `run-binary.sh`

A full read of a generated file of 5M rows with two string columns stored `PLAIN`, without a
dictionary (SNAPPY): `text`, required, of 4 to 60 ASCII letters, and `note`, optional, null
in one row of ten, of 8 to 24 letters. `hardwoodColumnViews` reads every value through the
column readers' byte views, `hardwoodRowStrings` every value as a `String` through the row
reader. The gate checks that every page of both columns is `PLAIN` and that both contenders
agree with parquet-java. Needs hardwood-core 1.1.0.Beta2 or later.

## Mixed read — `run-mixed.sh`

Reads `id` together with one more column of a generated file of 2M rows, uncompressed,
every column `PLAIN`: `id`, a required uniform random `INT64`; `address`, an optional struct
whose optional `INT32` `city` is null in about 2 % of rows; `tags`, a required list of one to
eight `INT32`; `code`, an optional `INT32` holding each row's `address.city` as a top-level
column. Each read runs through the row reader (`hardwoodRow…`) and through one
`ColumnReaders` over both columns (`hardwoodColumn…`), summing `id` and the second column's
present values:

| Contenders | Columns |
| --- | --- |
| `…Id` | `id` alone, the baseline for the reads below |
| `…IdCity`, `…IdCityFiltered` | `id`, `address.city` |
| `…IdTags`, `…IdTagsFiltered` | `id`, `tags` |
| `hardwoodRowIdCode` | `id`, `code`: the reference for `hardwoodRowIdCity`, the same values read as a top-level column |

The filtered reads keep `id > 0`, about half the rows. The regression preset times the
eight two-column reads; `…Id` and `hardwoodRowIdCode` are references for comparisons within
one version and run outside it. The contenders share one context for
the trial rather than open one per operation, since the shortest read takes about 1 ms. The
gate checks that every column is `PLAIN` without a dictionary and that every contender
agrees with parquet-java.

## Nullable scan — `run-nullable.sh`

A full read of three optional fixed-width columns through the column readers, over two
generated files of 5M rows, uncompressed: one with 10 % and one with 50 % nulls, drawn at
random per row and column, so every page interleaves nulls and values. `plain` is a `DOUBLE`
stored `PLAIN`, `split` a `DOUBLE` stored `BYTE_STREAM_SPLIT`, `dict` an `INT64` of 1,000
distinct values, dictionary-encoded; the doubles are a seeded random walk rounded to two
decimals. `hardwoodColumns` sums the raw bits of every non-null value, masked by the
validity bitmap rather than branched on, so that the consumer does not mispredict at random
nulls and the time is the reader's. It runs once per file (`--nulls`). The gate checks that
every column chunk is stored as its column's name says and that the read agrees with
parquet-java.

## Floating-point encodings — `run-encodings.sh`

The 11 `DOUBLE` columns of NYC taxi 2025-01 (fares, distances, tips, tolls and surcharges,
two-digit decimals, some nullable), the first 1M rows in row groups of 16 MB, under each
encoding a `DOUBLE` column can take: `AUTO` (dictionary or `PLAIN` per chunk, the default),
`PLAIN`, `BYTE_STREAM_SPLIT` and `ALP`, each uncompressed and with ZSTD. Per pair,
`hardwoodRead` scans every column of a file written under it with the column reader, and
`hardwoodWrite` writes the columns to memory with the column writer.

The read files are written by the first Hardwood version that runs, so every version of a
regression run reads the same bytes. The gate writes every pair, reads it back bit for bit
against the source values, and checks that its column chunks declare the encoding named.
Each pair's compressed column-chunk bytes go into the meta sidecar
(`bytes.<ENCODING>_<CODEC>`). Needs Hardwood's writer (1.1.0.Beta1 and later); `ALP` runs
from 1.1.0.CR1 on, and is left out on an older version.

## 1BRC over Parquet — `run-1brc.sh`

The [One Billion Row Challenge](https://github.com/gunnarmorling/1brc) over Parquet: min,
mean and max of `measurement` per `station`, over a generated file of 100M rows
(`--rows 1000000000` for the full challenge). parquet-java writes it from a seeded generator
with the original challenge's 413 stations, in row groups of 2^20 rows with both columns
dictionary-encoded (ZSTD).

| Contender | Read |
| --- | --- |
| `hardwoodColumnIds` | aggregates by dictionary entry id on one consumer thread |
| `hardwoodColumnSplits` | the same over contiguous row-group byte ranges, one reader and consumer per available processor, merging the tables |
| `hardwoodColumnFanOut` | one column reader handing each batch's arrays to one of as many aggregating workers as there are available processors, merging their tables |
| `hardwoodRowReader` | each row with `getString` and `getDouble` into a `HashMap`; not in the regression preset, since the per-row lookup takes most of its time |

The column contenders need `hardwood-core` 1.1.0.Beta2 or later. The generator records the
aggregate of the values it draws next to the file, and the gate checks that every page is
dictionary-encoded and that every contender prints that aggregate.

## Iceberg table scans — `run-iceberg.sh`

Reads Iceberg tables into records, planning included, through iceberg-java's `IcebergGenerics`
and through `HardwoodGenerics` of the `hardwood-iceberg-java` module. Both read on the calling
thread, so there is no single-core pass, and the caller reads every field of every record.
`run-flat.sh` compares the record readers below this layer.

Iceberg writes the tables at its default settings (ZSTD), one data file each: the taxi month
2025-01 (3.5M rows, 20 columns, 55 MB), TPC-H `lineitem` at scale factor 1 (6.0M rows,
16 columns, 148 MB) and the first 300,000 rows of the Overture places file `run-nested.sh` reads
(17 columns with 55 leaves, 34 MB).

| Scan | Reads |
| --- | --- |
| `TAXI`, `LINEITEM` | every record |
| `PLACES` | every record, with structs, lists and lists of structs. The maps of the file are all null, so the scan says nothing about maps |
| `TAXI_FILTER` | `fare_amount > 100`: 8,049 rows, spread over the file |
| `DELETION_VECTOR` | `TAXI` with every 20th row deleted |
| `DELETION_VECTOR_RUNS` | `TAXI` with every other run of 100,000 rows deleted |
| `REWRITTEN`, `REWRITTEN_RUNS` | the rows the two scans above return, from files without the deleted ones; Hardwood only |

Iceberg reads the deletion vectors for both libraries. What they cost Hardwood is its time over
the `REWRITTEN` scan of the same rows, not over `TAXI`, which returns more.

The gate checks that both libraries return the same rows in the same order, and that Hardwood
read the files itself rather than leave them to Iceberg's reader.

The benchmark is a Maven project of its own under `iceberg/`, which keeps Iceberg's parquet-java
and Hadoop off the main project's classpath. It needs `hardwood-iceberg-java` in the local
repository and, to generate `lineitem`, Python 3.14. The first run downloads the Overture file (about
650 MB) unless `target/overture-maps-data` has it. It has no `--regression` preset.

**Charts** (`make-iceberg-chart.py`): `iceberg_scans.svg`, ms/op, the two libraries per scan, and
for the scans with deletes Hardwood's time without the deleted rows.

## Flink SQL queries — `run-flink.sh`

Runs SQL queries on a Flink 2.3 cluster, over tables read through Flink's `parquet` format
(parquet-java) and through `hardwood-parquet` of the `hardwood-flink` module. The cluster is a
Flink distribution set up as Hardwood's documentation describes: two TaskManagers of two slots
each, Hardwood's JARs in `lib/`, and jobs of parallelism 4 submitted through the SQL client. A
time is a job's duration as Flink reports it, which leaves planning out.

| Workload | Data | Query |
| --- | --- | --- |
| `full` | taxi, 2025-01 to 2025-03 | an aggregate of each of the 20 columns |
| `window` | taxi | three sums over the pickups of a week, which statistics confine to some of the row groups |
| `location` | taxi | three sums over one pickup zone, about 4 % of the rows, with some in every row group |
| `q1`, `q6` | TPC-H `lineitem`, scale factor 3, four Snappy files | TPC-H's queries 1 and 6; the rows are in no order of `l_shipdate`, so no row group is skipped |
| `join` | `lineitem` and `supplier` | sales per nation of the supplier; a planner that knows the size of `supplier` broadcasts it, and otherwise shuffles all of `lineitem` |
| `nested` | the Overture places file `run-nested.sh` reads | strings, lists and structs of four columns |
| `lookup` | 10M generated events, four files | the row of one `trace_id`, a random UUID, with a Bloom filter per row group |

`hardwood-parquet` skips what the filters of `window`, `location`, `q6` and `lookup` rule out, by
statistics, dictionaries, Bloom filters and page indexes. Flink's `parquet` takes no filters: it reads
every row of the columns a query needs, and Flink filters them. The other queries compare the reads
alone.

Flink adds its own work to every query, which both formats pay: most of the CPU time of `join` and
`q1` is its join and its decimal aggregation, and a job that reads 30,000 rows takes about 100 ms on
a Ryzen 9 9950X. The aggregates read every column they name, as a field no operator reads is not decoded.

The S3 workloads (`full`, `window`, `location` and `lookup` by default) read the same files through
`flink-s3-fs-hadoop` with the `random` input policy, from `s3-env.sh`'s Toxiproxy with 30 ms and
80 MB/s per connection. `flink/s3-listing.sh` puts an S3Proxy behind it, as Flink lists a table's
directory.

`--forks` counts clusters, each started fresh for one format and storage, with the formats taking
turns to go first. `--warmup` and `--meas` count jobs per query in a cluster. Every run compares the
rows all its jobs returned, and reports no time if two differ or one holds a `NULL`, which would mean
a column without values; the gate does only that. `DOUBLE` sums may differ by 1e-9, as the order files are read in varies. Beside the job times, the script
prints the CPU time of the TaskManagers, JIT compilation and garbage collection included, and what
a job read from S3, which the meta sidecar holds as `bytes.<format>[s3:<workload>]`: the bytes
Toxiproxy passed on, headers included.

It needs Linux, a JDK 21 to 23 as `JAVA_HOME`, Python 3.14, `hardwood-flink` in the local
repository, and the files `run-flat.sh` and `run-nested.sh` download. It has no `--regression`
preset.

**Charts** (`make-flink-chart.py`): `flink_sql.svg`, ms per job, the two formats per query, from
local disk and from S3, and what each read from S3.

## 1BRC across engines — `run-1brc-engines.sh`

`run-1brc.sh`'s file and aggregate, computed by one program per engine and timed by
[hyperfine](https://github.com/sharkdp/hyperfine) from process start to printed result, with
the OS page cache warm (10 runs after 2 warmup runs; `--runs`, `--warmup`). Every engine uses
all cores.

- **Hardwood** runs `OneBrc` on the JVM with a class path of `hardwood-core` and `zstd-jni`
  only, and an AOT cache the script writes from one training run over the file: the column
  reader by dictionary id, one row-group byte-range split per processor.
- **DuckDB** runs its CLI, downloaded at the version the script pins.
- **Polars** and **PyArrow** run a script each from `engines/`, in a venv with the versions
  `python/requirements.txt` pins.

Before timing, the script checks every output against the aggregate the generator recorded.
Results go to `target/engines/`, with the engine, JVM and machine versions beside them.
Needs hyperfine and Python 3.14, as `python3` or `python3.14`.

## Writes — `run-write.sh`

500K flat, taxi-shaped records (six columns, nulls in two) written to memory through
Hardwood's column writer (`hardwoodColumnar`) and row writer (`hardwoodRow`), SNAPPY and
ZSTD, so the number is encode throughput. `hardwoodColumnarTaxi` writes the last million
rows of NYC taxi 2025-01 through the column writer, every column with the source file's types
and annotations, in row groups of about 120,000 rows. Its numeric columns keep dictionaries of
1 to about 10,000 entries per row group; its timestamps keep one of 62,000 to 71,000 entries in the
first four row groups and fall back to `PLAIN` in the others; five of its columns turn null
part way through one row group and stay null to the end. The generated records hold unique
numeric columns and small string dictionaries instead. Each file is read back and checked
before timing. The meta sidecar records each codec's compressed column-chunk bytes
(`bytes.SNAPPY`, `bytes.ZSTD`, `bytes.taxi-SNAPPY`, `bytes.taxi-ZSTD`), so a version that
writes larger files shows there even where the time does not move. Needs Hardwood's writer
(1.1.0.Beta1 and later).

## S3 reads — `run-s3.sh`

Hardwood's column reader against Caddy, a static file server, behind Toxiproxy on the loopback
interface, which adds 30 ms first-byte latency and caps each connection at 80 MB/s
(`S3_LATENCY_MS`, `S3_BANDWIDTH_KBPS`):

| Contender | Read |
| --- | --- |
| `hardwoodProjectedScan` | 3 non-adjacent of 20 taxi columns, one month |
| `hardwoodFilteredScan` | a selective range predicate over the filter corpus, with its page index |
| `hardwoodMultiFileScan` | one column across 12 taxi files through one multi-file reader |
| `hardwoodManySmallFiles` | every column of 200 files of 100 KiB to 5 MiB through one multi-file reader: one row group each, written by PyArrow (SNAPPY, dictionary, page index on), sizes spread log-uniformly and shuffled |
| `hardwoodWideFilteredScan` | a range predicate keeping the first page of every row group, projecting 3 of 200 columns, over a generated file of 40 row groups with 20 pages per column chunk (a 5.3 MB page index); each row group's data is under the coalescing gap, so the read fetches it whole |
| `hardwoodBloomLookup` | an equality probe for a key no row holds and every bloom filter rejects (chosen when the file is generated, and checked on every run), over a generated file of 200 row groups with a unique, unclustered `INT64` key and a bloom filter of tens of KB per row group; statistics keep every row group and its bloom filter drops it |
| `hardwoodLargeBloomLookup` | the same kind of probe over 6 row groups of 800,000 rows (about 13 MB of data each) whose bloom filters are 1 MiB each, sized for their keys at 1 % FPP, read under an index-window budget of 1 MiB, so each row group's filter is larger than one window's budget |
| `hardwoodFixedSizeBloomLookup` | the same kind of probe over 20 row groups of 20,000 rows (about 320 KB of data each) whose bloom filters are 1 MiB each, parquet-java's default size when the writer is given no NDV, so the filters are about three times the size of the data they guard |
| `hardwoodLocalBesideRemote` | the projected scan of the local copy of the first month, on a context whose pool a remote projected scan of the same month shares, repeated on a thread of its own for the whole iteration |
| `hardwoodRemoteBesideWideRemote` | the projected scan of the first month, on a context whose pool a remote scan of every column of the same month shares, repeated on a thread of its own for the whole iteration |

**Request counts.** Each read is checked against the same read of the local file, and its
request and byte counts go into the meta sidecar:

| Keys | Holds |
| --- | --- |
| `requests.*`, `bytes.*` | every read's requests and bytes |
| `indexRequests.*`, `indexBytes.*` | the wide read's requests overlapping the page-index region, and their bytes |
| `wide.indexRegionBytes`, `wide.neededIndexBytes` | the wide file's page-index size, and the index bytes the read needs |
| `manySmallFiles.requestsPerFile`, `manySmallFiles.requestsPerFileDistribution` | the many-small-files read's requests per file, and their distribution as `requests:files` |
| `manySmallFiles.band.<band>.*` | its files, requests and bytes per band of file size, bounded at 64 KiB, 256 KiB and 1 MiB |

The three bloom lookups read nothing but the footer and the bloom filters, so their request
counts are the footer reads plus the bloom-filter reads.

**Many small files.** `hardwoodManySmallFiles` is left out of `--regression`: one read takes
about 8 s at 30 ms, longer than another contender's whole preset, and about 50 s at 235 ms,
where this run takes about 3 min:

```sh
S3_LATENCY_MS=235 ./run-s3.sh --include hardwoodManySmallFiles --warmup 0 --meas 2 --time 1
```

Outside `--regression`, `run-s3.sh` writes its files on first use, with PyArrow and NumPy
in a virtualenv under `target/` of the versions `python/requirements.txt` pins (needs
Python 3.14, as `python3` or `python3.14`), and gates the contender only when the run
includes it. The gate compares the row count with the manifest and a sum per column with the
local read's, exactly.

**The endpoint.** `./s3-env.sh start | stop | status` runs it, downloaded into
`target/s3-env/` on first use and pinned to two cores where `taskset` exists (`S3_ENV_CPUS`,
default the last two online cores); the benchmark runs on the other cores. A read sends nothing
but signed GETs of a byte range or a suffix range to path-style URLs, which Caddy serves from
`target/s3-env/data/` as HTTP range requests, ignoring the signature. Caddy has no JIT, so the
endpoint is as fast in a run's first fork as in its last; the benchmark records the servers,
their versions and core count in its meta sidecar (`endpoint`), and a change to them starts
new epochs. `run-s3.sh` starts the endpoint when it is not running and stops it
afterwards; an endpoint already running with other settings is an error.

## S3 writes — `run-s3-write.sh`

4M flat, taxi-shaped records (the fixture of `run-write.sh`, about 52 MB under ZSTD) written
through the endpoint's write port, 18082, which adds the 30 ms latency to each response and
caps the bandwidth of each connection's uploads at 80 MB/s. Behind it is S3Proxy
holding objects in memory, so completing a multipart upload costs no on-disk copy of the
object, which S3 does not pay either:

| Contender | Sink |
| --- | --- |
| `hardwoodS3` | Hardwood's column writer into `S3Source.outputFile`: 8 MiB parts, up to four uploading in the background while the writer fills the next |
| `parquetJavaS3` | parquet-java's `ExampleParquetWriter` into S3A, heap-buffered: 8 MiB parts (`fs.s3a.multipart.size`, lowered from 64 MiB), up to four uploading while writing continues (`fs.s3a.fast.upload.active.blocks`). Creating the file with overwrite first probes the key, one round trip more than `hardwoodS3` makes |
| `hardwoodMemory`, `parquetJavaMemory` | the same writes to memory |

Both writers use the same page targets (1 MiB or 20,000 rows), row-group target, dictionary
page limit and page checksums. An S3 contender's time less its writer's memory time is what
the upload adds. Before timing, both objects are read back through Hardwood and every column
checked against the fixture, as `run-write.sh` checks its files; the meta sidecar records
each object's compressed column-chunk bytes (`bytes.hardwood`, `bytes.parquetJava`), the
part size and the endpoint's latency and bandwidth. The benchmark is in a package of its own,
`s3write`, builds on the `write` package's classes, and needs `S3Source.outputFile`
(1.1.0.CR1 and later).

**PyArrow and DuckDB.** `run-s3-write-python.sh` runs them beside it, in a virtualenv under
`target/` of the versions `python/requirements.txt` pins (needs Python 3.14, as `python3` or
`python3.14`). Run `./run-s3-write.sh --gate` first: each engine rewrites the file the gate
wrote (`target/s3-write-fixture.parquet`, so every writer encodes the same values) to memory or
a local file and to the write port, ZSTD, with the fixture file's row-group size.

- PyArrow runs at its default ZSTD level (1) and at level 3, and writes the page index and
  page checksums, as the Java writers do. It uploads in parts of its own fixed size, in the
  background.
- DuckDB runs on one thread and on all but the endpoint's cores, with 8 MB upload parts (from
  its default of about 80 MB, which would send this file as one part after encoding ends).

Every output is read back and compared with the source table; the script prints each
contender's mean and median.
