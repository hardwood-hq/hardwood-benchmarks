/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.iceberg;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.IcebergBuild;
import org.apache.iceberg.Table;
import org.apache.iceberg.data.GenericRecord;
import org.apache.iceberg.data.IcebergGenerics;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.types.Types;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import dev.hardwood.benchmarks.BenchReport;
import dev.hardwood.benchmarks.nested.OvertureMapsDownloader;
import dev.hardwood.iceberg.generics.HardwoodGenerics;

/// Scans of Iceberg tables into records, planning included, through iceberg-java's
/// `IcebergGenerics` and through `HardwoodGenerics`, both on the calling thread. Every field of
/// every record is read, those of its structs included, as Hardwood's records convert a value when it
/// is asked for.
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
public class IcebergScanBenchmark {

    private static final Path TABLES = IcebergTables.DIR;

    @State(Scope.Benchmark)
    public static class IcebergScans {

        @Param({ "TAXI", "TAXI_FILTER", "LINEITEM", "PLACES", "DELETION_VECTOR", "DELETION_VECTOR_RUNS" })
        public Scan scan;

        private Table table;

        @Setup
        public void load() {
            table = scan.load(TABLES);
        }
    }

    /// The scans of [IcebergScans], and the two that show what deletes cost Hardwood.
    @State(Scope.Benchmark)
    public static class HardwoodScans {

        @Param({ "TAXI", "TAXI_FILTER", "LINEITEM", "PLACES", "DELETION_VECTOR", "DELETION_VECTOR_RUNS",
                "REWRITTEN", "REWRITTEN_RUNS" })
        public Scan scan;

        private Table table;

        @Setup
        public void load() {
            table = scan.load(TABLES);
        }
    }

    @Benchmark
    public long icebergGenerics(IcebergScans state, Blackhole blackhole) throws IOException {
        return consume(iceberg(state.table, state.scan), nested(state.table), blackhole);
    }

    @Benchmark
    public long hardwoodGenerics(HardwoodScans state, Blackhole blackhole) throws IOException {
        return consume(hardwood(state.table, state.scan), nested(state.table), blackhole);
    }

    private static CloseableIterable<Record> iceberg(Table table, Scan scan) {
        return IcebergGenerics.read(table).where(scan.filter()).build();
    }

    private static CloseableIterable<Record> hardwood(Table table, Scan scan) {
        return HardwoodGenerics.read(table).where(scan.filter()).build();
    }

    /// Whether each field of the table is a struct, list or map. A record of a table with deletes may
    /// hold another field after them, which the scan reads for itself.
    private static boolean[] nested(Table table) {
        List<Types.NestedField> columns = table.schema().columns();
        boolean[] nested = new boolean[columns.size()];
        for (int i = 0; i < nested.length; i++) {
            nested[i] = columns.get(i).type().isNestedType();
        }
        return nested;
    }

    private static long consume(CloseableIterable<Record> scan, boolean[] nested, Blackhole blackhole)
            throws IOException {
        long rows = 0;
        try (CloseableIterable<Record> records = scan) {
            for (Record record : records) {
                for (int field = 0; field < nested.length; field++) {
                    if (nested[field]) {
                        consumeNested(record.get(field), blackhole);
                    }
                    else {
                        blackhole.consume(record.get(field));
                    }
                }
                rows++;
            }
        }
        return rows;
    }

    private static void consumeNested(Object value, Blackhole blackhole) {
        switch (value) {
            case Record struct -> {
                for (int field = 0; field < struct.size(); field++) {
                    consumeNested(struct.get(field), blackhole);
                }
            }
            case List<?> list -> {
                for (Object element : list) {
                    consumeNested(element, blackhole);
                }
            }
            case Map<?, ?> map -> {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    consumeNested(entry.getKey(), blackhole);
                    consumeNested(entry.getValue(), blackhole);
                }
            }
            case null, default -> blackhole.consume(value);
        }
    }

    private record Checksum(long rows, long hash) {
    }

    /// Fails unless both libraries return the same rows in the same order, and unless Hardwood read
    /// the files itself rather than leave them to Iceberg's reader.
    private static void gate(Scan scan) throws IOException {
        Table table = scan.load(TABLES);
        Checksum expected = checksum(iceberg(table, scan), table, false);
        Checksum actual = checksum(hardwood(table, scan), table, true);
        if (!expected.equals(actual)) {
            throw new IllegalStateException(scan + ": IcebergGenerics returns " + expected + ", HardwoodGenerics "
                    + actual);
        }
        System.out.printf("Gate passed: %s, %,d rows%n", scan, actual.rows());
    }

    private static Checksum checksum(CloseableIterable<Record> scan, Table table, boolean byHardwood)
            throws IOException {
        int fields = table.schema().columns().size();
        long rows = 0;
        long hash = 0;
        try (CloseableIterable<Record> records = scan) {
            for (Record record : records) {
                if (byHardwood && record instanceof GenericRecord) {
                    throw new IllegalStateException("HardwoodGenerics left a file to Iceberg's reader");
                }
                long row = 0;
                for (int field = 0; field < fields; field++) {
                    row = combine(row, hash(record.get(field)));
                }
                // in the order of the rows, as each table is one file
                hash = combine(hash, row);
                rows++;
            }
        }
        return new Checksum(rows, hash);
    }

    /// Of the contents of a nested value, as Iceberg's records have no hash of theirs. A null differs from
    /// an empty or zero value, and a value from the same one in a neighbouring list.
    private static long hash(Object value) {
        return switch (value) {
            case null -> 0x632BE59BD9B4E019L;
            case Record struct -> {
                long hash = combine(1, struct.size());
                for (int field = 0; field < struct.size(); field++) {
                    hash = combine(hash, hash(struct.get(field)));
                }
                yield hash;
            }
            case List<?> list -> {
                long hash = combine(2, list.size());
                for (Object element : list) {
                    hash = combine(hash, hash(element));
                }
                yield hash;
            }
            case Map<?, ?> map -> {
                long hash = combine(3, map.size());
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    hash = combine(combine(hash, hash(entry.getKey())), hash(entry.getValue()));
                }
                yield hash;
            }
            default -> value.hashCode();
        };
    }

    /// The 64-bit finalizer of MurmurHash3, over both: it keeps the sums of two sequences from agreeing
    /// where one value has moved between them.
    private static long combine(long hash, long next) {
        long mixed = hash * 31 + next;
        mixed = (mixed ^ (mixed >>> 33)) * 0xFF51AFD7ED558CCDL;
        mixed = (mixed ^ (mixed >>> 33)) * 0xC4CEB9FE1A85EC53L;
        return mixed ^ (mixed >>> 33);
    }

    public static void main(String[] args) throws Exception {
        String param = System.getProperty("perf.param");
        // Gate-check mode: verify both libraries agree, then exit, without JMH.
        if (Boolean.getBoolean("perf.gate")) {
            for (Scan scan : Scan.values()) {
                if (param == null || param.isBlank() || scan.name().equals(param)) {
                    gate(scan);
                }
            }
            return;
        }
        Table taxi = Scan.TAXI.load(TABLES);
        Table lineitem = Scan.LINEITEM.load(TABLES);
        Table places = Scan.PLACES.load(TABLES);
        BenchReport.fixture(dataFile(taxi), dataFile(lineitem), dataFile(places));
        BenchReport.writeRunParams(rows(taxi), Files.size(dataFile(taxi)), "iceberg", IcebergBuild.version(),
                "lineitemRows", Long.toString(rows(lineitem)), "lineitemBytes",
                Long.toString(Files.size(dataFile(lineitem))),
                "placesRows", Long.toString(rows(places)),
                "placesRelease", OvertureMapsDownloader.releaseOf(IcebergTables.PLACES));

        ChainedOptionsBuilder opts = new OptionsBuilder()
                .include(BenchReport.includePattern(IcebergScanBenchmark.class))
                .warmupIterations(Integer.getInteger("perf.warmup", 3))
                .measurementIterations(Integer.getInteger("perf.meas", 5))
                .warmupTime(TimeValue.seconds(Integer.getInteger("perf.time", 2)))
                .measurementTime(TimeValue.seconds(Integer.getInteger("perf.time", 2)))
                .forks(Integer.getInteger("perf.forks", 1))
                .shouldFailOnError(true);
        if (param != null && !param.isBlank()) {
            opts.param("scan", param);
        }
        System.getProperties().forEach((key, value) -> {
            if (((String) key).startsWith("perf.")) {
                opts.jvmArgsAppend("-D" + key + "=" + value);
            }
        });
        // Optional profilers, e.g. -Dperf.prof=gc,stack
        String prof = System.getProperty("perf.prof");
        if (prof != null && !prof.isBlank()) {
            for (String profiler : prof.split(",")) {
                String[] parts = profiler.trim().split(":", 2);
                opts.addProfiler(parts[0], parts.length == 2 ? parts[1] : "");
            }
        }
        Collection<RunResult> results = BenchReport.run(opts, IcebergScanBenchmark.class);
        BenchReport.appendMsPerOpTsv(results, IcebergScanBenchmark.class);
    }

    private static long rows(Table table) {
        return Long.parseLong(table.currentSnapshot().summary().get("total-records"));
    }

    /// The one data file of `table`.
    private static Path dataFile(Table table) {
        try (CloseableIterable<FileScanTask> files = table.newScan().planFiles()) {
            return Path.of(files.iterator().next().file().location());
        }
        catch (IOException e) {
            throw new UncheckedIOException("Cannot plan " + table, e);
        }
    }
}
