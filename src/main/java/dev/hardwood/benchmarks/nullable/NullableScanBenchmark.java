/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.avro.generic.GenericRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.column.Encoding;
import org.apache.parquet.column.EncodingStats;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.hadoop.util.HadoopInputFile;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import dev.hardwood.HardwoodContext;
import dev.hardwood.InputFile;
import dev.hardwood.benchmarks.BenchContext;
import dev.hardwood.benchmarks.BenchReport;
import dev.hardwood.benchmarks.compat.validity.LeafValidity;
import dev.hardwood.reader.ColumnReader;
import dev.hardwood.reader.ColumnReaders;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.schema.ColumnProjection;

/// Nullable scan: a full read of three optional fixed-width columns whose nulls fall at random
/// rows ([NullableFileGenerator]), under `PLAIN`, `BYTE_STREAM_SPLIT` and a dictionary, at 10
/// and 50 % nulls.
///
/// Witnesses how a page whose nulls and values interleave is decoded into a batch
/// (hardwood-hq/hardwood#2003): `hardwoodColumns` reads the three columns through the column
/// readers and sums the raw bits of every non-null value, masked by the validity bitmap.
///
/// The benchmark is regression-only: no publication cites it, and the files have one size,
/// so runs of any two Hardwood versions read the same bytes.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
public class NullableScanBenchmark {

    private static final long ROWS = 5_000_000L;
    private static final String[] NULL_PERCENTS = { "10", "50" };
    private static final String[] COLUMNS = NullableFileGenerator.COLUMNS;

    /// Percentage of rows null in each column.
    @Param({ "10", "50" })
    private int nulls;

    private Path file;

    /// Non-null values read and the sum of their raw bits.
    public record Result(long values, long bits) {}

    @Setup(Level.Trial)
    public void setup() throws IOException {
        file = NullableFileGenerator.ensure(ROWS, nulls);
    }

    /// Column readers over the three columns, summing each non-null value's raw bits.
    @Benchmark
    public Result hardwoodColumns() throws IOException {
        return scan(file);
    }

    private static Result scan(Path file) throws IOException {
        long values = 0;
        long bits = 0;
        try (HardwoodContext context = BenchContext.create();
             ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file), context);
             ColumnReaders columns = reader.buildColumnReaders(ColumnProjection.columns(COLUMNS)).build()) {
            ColumnReader plain = columns.getColumnReader("plain");
            ColumnReader split = columns.getColumnReader("split");
            ColumnReader dict = columns.getColumnReader("dict");
            while (columns.nextBatch()) {
                int count = plain.getRecordCount();
                long[] plainWords = LeafValidity.of(plain).words();
                long[] splitWords = LeafValidity.of(split).words();
                long[] dictWords = LeafValidity.of(dict).words();
                values += present(plainWords, count) + present(splitWords, count) + present(dictWords, count);
                bits += presentBits(plain.getDoubles(), plainWords, count)
                        + presentBits(split.getDoubles(), splitWords, count)
                        + presentBits(dict.getLongs(), dictWords, count);
            }
        }
        return new Result(values, bits);
    }

    /// The number of present values among the first `count`, from the validity bitmap `words`
    /// (`null`: none is null).
    private static long present(long[] words, int count) {
        if (words == null) {
            return count;
        }
        long present = 0;
        int full = count >>> 6;
        for (int w = 0; w < full; w++) {
            present += Long.bitCount(words[w]);
        }
        int rest = count & 63;
        if (rest > 0) {
            present += Long.bitCount(words[full] & ((1L << rest) - 1));
        }
        return present;
    }

    /// The sum of the raw bits of the present values among the first `count`. Masked by the
    /// bitmap rather than branched on, so the consumer does not mispredict at random nulls and
    /// the time stays the reader's.
    private static long presentBits(double[] values, long[] words, int count) {
        long bits = 0;
        if (words == null) {
            for (int i = 0; i < count; i++) {
                bits += Double.doubleToRawLongBits(values[i]);
            }
            return bits;
        }
        for (int i = 0; i < count; i++) {
            bits += Double.doubleToRawLongBits(values[i]) & -((words[i >>> 6] >>> i) & 1L);
        }
        return bits;
    }

    /// As [#presentBits(double[],long[],int)], for `INT64` values.
    private static long presentBits(long[] values, long[] words, int count) {
        long bits = 0;
        if (words == null) {
            for (int i = 0; i < count; i++) {
                bits += values[i];
            }
            return bits;
        }
        for (int i = 0; i < count; i++) {
            bits += values[i] & -((words[i >>> 6] >>> i) & 1L);
        }
        return bits;
    }

    /// Correctness gate, outside JMH: every column must be stored as its name says, and the
    /// Hardwood read must agree with a parquet-java scan.
    private static void gate(Path file) throws IOException {
        Configuration conf = new Configuration();
        HadoopInputFile input = HadoopInputFile.fromPath(
                new org.apache.hadoop.fs.Path(file.toAbsolutePath().toString()), conf);
        try (org.apache.parquet.hadoop.ParquetFileReader reader =
                     org.apache.parquet.hadoop.ParquetFileReader.open(input)) {
            for (BlockMetaData block : reader.getFooter().getBlocks()) {
                for (ColumnChunkMetaData column : block.getColumns()) {
                    checkEncoding(column);
                }
            }
        }

        long values = 0;
        long bits = 0;
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(input)
                .withConf(conf).build()) {
            GenericRecord record;
            while ((record = reader.read()) != null) {
                for (String name : COLUMNS) {
                    Object value = record.get(name);
                    if (value instanceof Double d) {
                        values++;
                        bits += Double.doubleToRawLongBits(d);
                    }
                    else if (value instanceof Long l) {
                        values++;
                        bits += l;
                    }
                }
            }
        }
        Result ref = new Result(values, bits);
        Result actual = scan(file);
        if (!actual.equals(ref)) {
            throw new IllegalStateException("hardwoodColumns disagrees with parquet-java on " + file + ": "
                    + actual + " vs " + ref);
        }
        System.out.printf("Gate passed for %s: every column is stored as named, and hardwoodColumns agrees "
                + "with parquet-java (%d values).%n", file, ref.values());
    }

    private static void checkEncoding(ColumnChunkMetaData column) {
        EncodingStats stats = column.getEncodingStats();
        String name = column.getPath().toDotString();
        boolean ok = stats != null && switch (name) {
            case "plain" -> !stats.hasDictionaryPages() && stats.getDataEncodings().equals(Set.of(Encoding.PLAIN));
            case "split" -> !stats.hasDictionaryPages()
                    && stats.getDataEncodings().equals(Set.of(Encoding.BYTE_STREAM_SPLIT));
            case "dict" -> stats.hasDictionaryPages() && !stats.hasNonDictionaryEncodedPages();
            default -> false;
        };
        if (!ok) {
            throw new IllegalStateException("Column " + name + " is not stored as its name says: " + stats);
        }
    }

    public static void main(String[] args) throws Exception {
        String requested = System.getProperty("perf.nulls");
        String[] percents = requested == null || requested.isBlank() ? NULL_PERCENTS : requested.split(",");
        List<Path> files = new ArrayList<>();
        for (String percent : percents) {
            files.add(NullableFileGenerator.ensure(ROWS, Integer.parseInt(percent)));
        }
        System.out.printf("Dataset: %,d rows, %s %% nulls%n", ROWS, String.join(", ", percents));
        if (Boolean.getBoolean("perf.gate")) {
            for (Path file : files) {
                gate(file);
            }
            return;
        }
        for (int i = 0; i < percents.length; i++) {
            BenchReport.fixture("hardwoodColumns[" + percents[i] + "]", files.get(i));
        }
        BenchReport.writeMeta("rows", Long.toString(ROWS));
        ChainedOptionsBuilder opts = new OptionsBuilder()
                .include(BenchReport.includePattern(NullableScanBenchmark.class))
                .warmupIterations(Integer.getInteger("perf.warmup", 3))
                .measurementIterations(Integer.getInteger("perf.meas", 5))
                .warmupTime(TimeValue.seconds(Integer.getInteger("perf.time", 2)))
                .measurementTime(TimeValue.seconds(Integer.getInteger("perf.time", 2)))
                .forks(Integer.getInteger("perf.forks", 1));
        opts.param("nulls", percents);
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
        Collection<RunResult> results = new Runner(opts.build()).run();
        BenchReport.appendMsPerOpTsv(results, NullableScanBenchmark.class);
    }
}
