/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.scattered;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.concurrent.TimeUnit;

import org.apache.avro.generic.GenericRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.util.HadoopInputFile;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import dev.hardwood.HardwoodContext;
import dev.hardwood.InputFile;
import dev.hardwood.benchmarks.BenchContext;
import dev.hardwood.benchmarks.BenchReport;
import dev.hardwood.benchmarks.EventFileGenerator;
import dev.hardwood.reader.ColumnReader;
import dev.hardwood.reader.ColumnReaders;
import dev.hardwood.reader.FilterPredicate;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.schema.ColumnProjection;

/// Scattered filter over several columns: `SELECT event_time, amount WHERE amount >= 200 AND
/// amount < 475 AND latency_ms < 250 AND category < 7` over the event log of [EventFileGenerator].
///
/// The three filter columns are uniform random, so about 1.9 % of the rows match, spread over
/// every page: no statistics prune anything, every row of the four columns is decoded and tested,
/// and the kept rows are compacted out of every batch. `latency_ms` and `category` serve the
/// filter alone and never reach the caller. The shape is that of TPC-H Q6.
///
/// The benchmark is regression-only: no publication cites it, and its file has one size, so runs
/// of any two Hardwood versions read the same bytes. Run with `run-scattered.sh`.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class ScatteredFilterBenchmark {

    // Both settings are in the file name, since EventFileGenerator.ensure skips a path that exists.
    private static final long ROWS = 10_000_000L;
    private static final int ROW_GROUP_MB = 16;
    private static final Path FILE = Path.of("target/scattered_filter_" + ROWS + "_" + ROW_GROUP_MB + "mb.parquet");

    private static final double AMOUNT_FROM = 200.0;
    private static final double AMOUNT_TO = 475.0;
    private static final double LATENCY_TO = 250.0;
    private static final int CATEGORY_TO = 7;

    /// The matching rows, the sum of their `event_time` and the sum of their `amount`.
    public record Result(long count, long eventTime, double amount) {}

    @Setup(Level.Trial)
    public void setup() throws IOException {
        ensureFile();
    }

    private static void ensureFile() throws IOException {
        EventFileGenerator.ensure(FILE, ROWS, ROW_GROUP_MB * 1024L * 1024L);
    }

    /// One [ColumnReaders] over `event_time` and `amount`, filtered on three columns.
    @Benchmark
    public Result hardwoodColumns() throws IOException {
        return columns();
    }

    private static Result columns() throws IOException {
        FilterPredicate filter = FilterPredicate.and(
                FilterPredicate.gtEq("amount", AMOUNT_FROM),
                FilterPredicate.lt("amount", AMOUNT_TO),
                FilterPredicate.lt("latency_ms", LATENCY_TO),
                FilterPredicate.lt("category", CATEGORY_TO));
        long count = 0;
        long eventTime = 0;
        double amount = 0.0;
        try (HardwoodContext context = BenchContext.create();
             ParquetFileReader reader = ParquetFileReader.open(InputFile.of(FILE), context);
             ColumnReaders columns = reader.buildColumnReaders(ColumnProjection.columns("event_time", "amount"))
                     .filter(filter)
                     .build()) {
            ColumnReader eventTimes = columns.getColumnReader(0);
            ColumnReader amounts = columns.getColumnReader(1);
            while (columns.nextBatch()) {
                int records = columns.getRecordCount();
                long[] times = eventTimes.getLongs();
                double[] values = amounts.getDoubles();
                for (int i = 0; i < records; i++) {
                    eventTime += times[i];
                    amount += values[i];
                }
                count += records;
            }
        }
        return new Result(count, eventTime, amount);
    }

    /// The same query answered by parquet-java: every record read, the predicate applied here.
    private static Result parquetJava() throws IOException {
        long count = 0;
        long eventTime = 0;
        double amount = 0.0;
        Configuration conf = new Configuration();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(HadoopInputFile.fromPath(
                new org.apache.hadoop.fs.Path(FILE.toAbsolutePath().toString()), conf)).withConf(conf).build()) {
            GenericRecord record;
            while ((record = reader.read()) != null) {
                double value = (Double) record.get("amount");
                if (value >= AMOUNT_FROM && value < AMOUNT_TO && (Double) record.get("latency_ms") < LATENCY_TO
                        && (Integer) record.get("category") < CATEGORY_TO) {
                    count++;
                    eventTime += (Long) record.get("event_time");
                    amount += value;
                }
            }
        }
        return new Result(count, eventTime, amount);
    }

    /// Correctness gate: the filter keeps 1.5 to 2.5 % of the rows, and Hardwood agrees with
    /// parquet-java. The rows arrive in file order in both, so the sums are equal exactly.
    private static void gate() throws IOException {
        Result expected = parquetJava();
        if (expected.count() < ROWS * 15 / 1000 || expected.count() > ROWS * 25 / 1000) {
            throw new IllegalStateException("The filter keeps " + expected.count() + " of " + ROWS + " rows");
        }
        Result actual = columns();
        if (!actual.equals(expected)) {
            throw new IllegalStateException("Hardwood disagrees with parquet-java: " + actual + " vs " + expected);
        }
        System.out.printf("Gate passed — Hardwood agrees with parquet-java (%d of %d rows).%n", expected.count(), ROWS);
    }

    public static void main(String[] args) throws Exception {
        ensureFile();
        // Gate-check mode: verify Hardwood agrees with parquet-java, then exit — no JMH.
        if (Boolean.getBoolean("perf.gate")) {
            gate();
            return;
        }
        BenchReport.fixture(FILE);
        BenchReport.writeRunParams(ROWS, Files.size(FILE), "rowGroupMb", Integer.toString(ROW_GROUP_MB));
        ChainedOptionsBuilder opts = new OptionsBuilder()
                .include(BenchReport.includePattern(ScatteredFilterBenchmark.class))
                .warmupIterations(Integer.getInteger("perf.warmup", 3))
                .measurementIterations(Integer.getInteger("perf.meas", 5))
                .warmupTime(TimeValue.seconds(Integer.getInteger("perf.time", 1)))
                .measurementTime(TimeValue.seconds(Integer.getInteger("perf.time", 1)))
                .forks(Integer.getInteger("perf.forks", 1));
        // JMH forks a fresh JVM that does not inherit -D props; forward perf.* so
        // the forked benchmark sees the same settings.
        System.getProperties().forEach((k, v) -> {
            if (((String) k).startsWith("perf.")) {
                opts.jvmArgsAppend("-D" + k + "=" + v);
            }
        });
        // Optional profilers, e.g. -Dperf.prof=gc,stack
        String prof = System.getProperty("perf.prof");
        if (prof != null && !prof.isBlank()) {
            for (String raw : prof.split(",")) {
                String p = raw.trim();
                int colon = p.indexOf(':');
                if (colon > 0) {
                    opts.addProfiler(p.substring(0, colon), p.substring(colon + 1));
                }
                else {
                    opts.addProfiler(p);
                }
            }
        }
        Collection<RunResult> results = BenchReport.run(opts, ScatteredFilterBenchmark.class);
        BenchReport.appendMsPerOpTsv(results, ScatteredFilterBenchmark.class);
    }
}
