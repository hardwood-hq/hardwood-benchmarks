/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.mixed;

import java.io.IOException;
import java.nio.file.Path;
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
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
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
import dev.hardwood.reader.FilterPredicate;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.reader.RowReader;
import dev.hardwood.row.PqIntList;
import dev.hardwood.row.PqList;
import dev.hardwood.row.PqStruct;
import dev.hardwood.schema.ColumnProjection;

/// Mixed read: a top-level column read together with a struct's leaf, or with a list, through
/// the row and the column readers, unfiltered and filtered on `id > 0` (about half the rows),
/// against the top-level column alone ([MixedReadFileGenerator]).
///
/// | Contender | Columns |
/// |---|---|
/// | `hardwoodRowId`, `hardwoodColumnId` | `id` alone |
/// | `hardwoodRowIdCity`, `hardwoodColumnIdCity`, and `…Filtered` | `id`, `address.city` |
/// | `hardwoodRowIdCode` | `id`, `code`: `address.city`'s values as a top-level column |
/// | `hardwoodRowIdTags`, `hardwoodColumnIdTags`, and `…Filtered` | `id`, `tags` |
///
/// Times a column without repetition read beside a struct's leaf or beside a list: the reads
/// whose path, flat or nested, hardwood-hq/hardwood#1169 decides column by column. The column
/// contenders read through one [ColumnReaders] over both columns. Every
/// contender sums `id` and the second column's present values into exact `long`s, the latter
/// masked by the validity bitmap rather than branched on.
///
/// The reads take 1 to 40 ms, so the contenders share one context for the trial rather than
/// open one per operation: starting a pool per operation would be a large share of the
/// shortest reads.
///
/// The benchmark is regression-only: no publication cites it, and the file has one size, so
/// runs of any two Hardwood versions read the same bytes.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class MixedReadBenchmark {

    private static final long ROWS = 2_000_000L;

    private static final ColumnProjection ID = ColumnProjection.columns("id");
    private static final ColumnProjection ID_CITY = ColumnProjection.columns("id", "address.city");
    private static final ColumnProjection ID_TAGS = ColumnProjection.columns("id", "tags");
    private static final ColumnProjection ID_CODE = ColumnProjection.columns("id", "code");

    private static final String[] CONTENDERS = {
            "hardwoodRowId", "hardwoodRowIdCity", "hardwoodRowIdCityFiltered", "hardwoodRowIdCode",
            "hardwoodRowIdTags", "hardwoodRowIdTagsFiltered", "hardwoodColumnId", "hardwoodColumnIdCity",
            "hardwoodColumnIdCityFiltered", "hardwoodColumnIdTags", "hardwoodColumnIdTagsFiltered" };

    private Path file;
    private HardwoodContext context;

    /// The sum of `id` and the sum of the second column's present values; `id` wraps.
    public record Result(long id, long other) {}

    @Setup(Level.Trial)
    public void setup() throws IOException {
        file = MixedReadFileGenerator.ensure(ROWS);
        context = BenchContext.create();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        context.close();
    }

    @Benchmark
    public Result hardwoodRowId() throws IOException {
        return rowsId(file, context);
    }

    @Benchmark
    public Result hardwoodRowIdCity() throws IOException {
        return rowsIdCity(file, null, context);
    }

    @Benchmark
    public Result hardwoodRowIdCityFiltered() throws IOException {
        return rowsIdCity(file, idPositive(), context);
    }

    @Benchmark
    public Result hardwoodRowIdCode() throws IOException {
        return rowsIdCode(file, context);
    }

    @Benchmark
    public Result hardwoodRowIdTags() throws IOException {
        return rowsIdTags(file, null, context);
    }

    @Benchmark
    public Result hardwoodRowIdTagsFiltered() throws IOException {
        return rowsIdTags(file, idPositive(), context);
    }

    @Benchmark
    public Result hardwoodColumnId() throws IOException {
        return columns(file, ID, null, context);
    }

    @Benchmark
    public Result hardwoodColumnIdCity() throws IOException {
        return columns(file, ID_CITY, null, context);
    }

    @Benchmark
    public Result hardwoodColumnIdCityFiltered() throws IOException {
        return columns(file, ID_CITY, idPositive(), context);
    }

    @Benchmark
    public Result hardwoodColumnIdTags() throws IOException {
        return columns(file, ID_TAGS, null, context);
    }

    @Benchmark
    public Result hardwoodColumnIdTagsFiltered() throws IOException {
        return columns(file, ID_TAGS, idPositive(), context);
    }

    /// Keeps about half the rows: `id` is a uniform random `long`.
    private static FilterPredicate idPositive() {
        return FilterPredicate.gt("id", 0L);
    }

    private static Result rowsId(Path file, HardwoodContext context) throws IOException {
        long id = 0;
        try (ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file), context);
             RowReader rows = rowReader(reader, ID, null)) {
            while (rows.hasNext()) {
                rows.next();
                id += rows.getLong(0);
            }
        }
        return new Result(id, 0);
    }

    private static Result rowsIdCity(Path file, FilterPredicate filter, HardwoodContext context) throws IOException {
        long id = 0;
        long city = 0;
        try (ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file), context);
             RowReader rows = rowReader(reader, ID_CITY, filter)) {
            while (rows.hasNext()) {
                rows.next();
                id += rows.getLong(0);
                if (!rows.isNull(1)) {
                    PqStruct address = rows.getStruct(1);
                    if (!address.isNull(0)) {
                        city += address.getInt(0);
                    }
                }
            }
        }
        return new Result(id, city);
    }

    private static Result rowsIdCode(Path file, HardwoodContext context) throws IOException {
        long id = 0;
        long code = 0;
        try (ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file), context);
             RowReader rows = rowReader(reader, ID_CODE, null)) {
            while (rows.hasNext()) {
                rows.next();
                id += rows.getLong(0);
                if (!rows.isNull(1)) {
                    code += rows.getInt(1);
                }
            }
        }
        return new Result(id, code);
    }

    private static Result rowsIdTags(Path file, FilterPredicate filter, HardwoodContext context) throws IOException {
        long id = 0;
        long tags = 0;
        try (ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file), context);
             RowReader rows = rowReader(reader, ID_TAGS, filter)) {
            while (rows.hasNext()) {
                rows.next();
                id += rows.getLong(0);
                PqList list = rows.getList(1);
                PqIntList values = list.ints();
                int size = list.size();
                for (int i = 0; i < size; i++) {
                    tags += values.get(i);
                }
            }
        }
        return new Result(id, tags);
    }

    private static RowReader rowReader(ParquetFileReader reader, ColumnProjection projection,
                                       FilterPredicate filter)
            throws IOException {
        ParquetFileReader.RowReaderBuilder builder = reader.buildRowReader().projection(projection);
        if (filter != null) {
            builder.filter(filter);
        }
        return builder.build();
    }

    /// Sums `id` and, when the projection names a second column, its present values, through one
    /// [ColumnReaders] over the projection.
    private static Result columns(Path file, ColumnProjection projection, FilterPredicate filter,
                                  HardwoodContext context)
            throws IOException {
        long id = 0;
        long other = 0;
        try (ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file), context)) {
            ParquetFileReader.ColumnReadersBuilder builder = reader.buildColumnReaders(projection);
            if (filter != null) {
                builder.filter(filter);
            }
            try (ColumnReaders columns = builder.build()) {
                ColumnReader idColumn = columns.getColumnReader(0);
                ColumnReader second = columns.getColumnCount() > 1 ? columns.getColumnReader(1) : null;
                while (columns.nextBatch()) {
                    int count = columns.getRecordCount();
                    long[] ids = idColumn.getLongs();
                    for (int i = 0; i < count; i++) {
                        id += ids[i];
                    }
                    if (second != null) {
                        other += presentSum(second.getInts(), LeafValidity.of(second).words(), second.getValueCount());
                    }
                }
            }
        }
        return new Result(id, other);
    }

    /// The sum of the present values among the first `count`, masked by the validity bitmap
    /// `words` (`null`: none is null) rather than branched on.
    private static long presentSum(int[] values, long[] words, int count) {
        long sum = 0;
        if (words == null) {
            for (int i = 0; i < count; i++) {
                sum += values[i];
            }
            return sum;
        }
        for (int i = 0; i < count; i++) {
            sum += values[i] & -(int) ((words[i >>> 6] >>> i) & 1L);
        }
        return sum;
    }

    /// Correctness gate, outside JMH: every column must be stored `PLAIN` without a dictionary,
    /// and every contender must agree with a parquet-java scan.
    private static void gate(Path file) throws IOException {
        Configuration conf = new Configuration();
        HadoopInputFile input = HadoopInputFile.fromPath(
                new org.apache.hadoop.fs.Path(file.toAbsolutePath().toString()), conf);
        try (org.apache.parquet.hadoop.ParquetFileReader reader =
                     org.apache.parquet.hadoop.ParquetFileReader.open(input)) {
            for (BlockMetaData block : reader.getFooter().getBlocks()) {
                for (ColumnChunkMetaData column : block.getColumns()) {
                    EncodingStats stats = column.getEncodingStats();
                    if (stats == null || stats.hasDictionaryPages()
                            || !stats.getDataEncodings().equals(Set.of(Encoding.PLAIN))) {
                        throw new IllegalStateException("Column " + column.getPath().toDotString()
                                + " is not stored PLAIN without a dictionary: " + stats);
                    }
                }
            }
        }

        // Sums over every row, then over the rows with id > 0: id, city, tags. `code` holds city's
        // values, so its contender is checked against city's sum.
        long[] all = new long[3];
        long[] kept = new long[3];
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(input)
                .withConf(conf).build()) {
            GenericRecord record;
            while ((record = reader.read()) != null) {
                long id = (Long) record.get("id");
                GenericRecord address = (GenericRecord) record.get("address");
                Integer city = address == null ? null : (Integer) address.get("city");
                long tags = 0;
                for (Object tag : (List<?>) record.get("tags")) {
                    tags += (Integer) tag;
                }
                add(all, id, city, tags);
                if (id > 0) {
                    add(kept, id, city, tags);
                }
            }
        }

        HardwoodContext context = BenchContext.create();
        try {
            FilterPredicate filter = idPositive();
            check("hardwoodRowId", rowsId(file, context), new Result(all[0], 0));
            check("hardwoodRowIdCity", rowsIdCity(file, null, context), new Result(all[0], all[1]));
            check("hardwoodRowIdCityFiltered", rowsIdCity(file, filter, context), new Result(kept[0], kept[1]));
            check("hardwoodRowIdCode", rowsIdCode(file, context), new Result(all[0], all[1]));
            check("hardwoodRowIdTags", rowsIdTags(file, null, context), new Result(all[0], all[2]));
            check("hardwoodRowIdTagsFiltered", rowsIdTags(file, filter, context), new Result(kept[0], kept[2]));
            check("hardwoodColumnId", columns(file, ID, null, context), new Result(all[0], 0));
            check("hardwoodColumnIdCity", columns(file, ID_CITY, null, context), new Result(all[0], all[1]));
            check("hardwoodColumnIdCityFiltered", columns(file, ID_CITY, filter, context),
                    new Result(kept[0], kept[1]));
            check("hardwoodColumnIdTags", columns(file, ID_TAGS, null, context), new Result(all[0], all[2]));
            check("hardwoodColumnIdTagsFiltered", columns(file, ID_TAGS, filter, context),
                    new Result(kept[0], kept[2]));
        }
        finally {
            context.close();
        }
        System.out.printf("Gate passed for %s: every column is PLAIN without a dictionary, and every contender "
                + "agrees with parquet-java.%n", file);
    }

    private static void add(long[] sums, long id, Integer city, long tags) {
        sums[0] += id;
        sums[1] += city == null ? 0 : city;
        sums[2] += tags;
    }

    private static void check(String contender, Result actual, Result expected) {
        if (!actual.equals(expected)) {
            throw new IllegalStateException(contender + " disagrees with parquet-java: " + actual + " vs " + expected);
        }
    }

    public static void main(String[] args) throws Exception {
        Path file = MixedReadFileGenerator.ensure(ROWS);
        System.out.printf("Dataset: %,d rows%n", ROWS);
        if (Boolean.getBoolean("perf.gate")) {
            gate(file);
            return;
        }
        for (String contender : CONTENDERS) {
            BenchReport.fixture(contender, file);
        }
        BenchReport.writeMeta("rows", Long.toString(ROWS));
        ChainedOptionsBuilder opts = new OptionsBuilder()
                .include(BenchReport.includePattern(MixedReadBenchmark.class))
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
        Collection<RunResult> results = new Runner(opts.build()).run();
        BenchReport.appendMsPerOpTsv(results, MixedReadBenchmark.class);
    }
}
