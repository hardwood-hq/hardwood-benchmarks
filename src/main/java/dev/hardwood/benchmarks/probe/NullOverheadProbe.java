/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.probe;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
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
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import dev.hardwood.HardwoodContext;
import dev.hardwood.InputFile;
import dev.hardwood.benchmarks.BenchContext;
import dev.hardwood.reader.ColumnReader;
import dev.hardwood.reader.ColumnReaders;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.schema.ColumnProjection;

/// Throwaway probe (#2003 follow-up): what nullability and repetition cost per value. Four files
/// of about 1M present DOUBLE values each, PLAIN, no dictionary, UNCOMPRESSED, V1 pages:
/// `required`; `optional_full`, optional and never null; `optional_half`, optional over 2M rows,
/// each null with probability 1/2; `list_half`, a required list of 1 to 9 optional doubles
/// (5 on average), each null with probability 1/2, over 2M elements. Each read sums the raw bits
/// of the present values, masked by the leaf validity.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 6, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class NullOverheadProbe {

    static final String[] SHAPES = { "required", "optional_full", "optional_half", "list_half" };

    @Param({ "required", "optional_full", "optional_half", "list_half" })
    private String shape;

    private Path file;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        file = ensure(shape);
    }

    @Benchmark
    public long[] read() throws IOException {
        return scan(file, shape.startsWith("list") ? "v.list.element" : "v");
    }

    /// Present values and the sum of their raw bits.
    static long[] scan(Path file, String column) throws IOException {
        long present = 0;
        long bits = 0;
        try (HardwoodContext context = BenchContext.create();
             ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file), context);
             ColumnReaders columns = reader.buildColumnReaders(ColumnProjection.columns(column)).build()) {
            ColumnReader v = columns.getColumnReader(column);
            while (columns.nextBatch()) {
                double[] values = v.getDoubles();
                int n = values.length;
                long[] words = v.getLeafValidity().words();
                if (words == null) {
                    present += n;
                    for (int i = 0; i < n; i++) {
                        bits += Double.doubleToRawLongBits(values[i]);
                    }
                }
                else {
                    for (int i = 0; i < n; i++) {
                        long bit = (words[i >>> 6] >>> i) & 1L;
                        present += bit;
                        bits += Double.doubleToRawLongBits(values[i]) & -bit;
                    }
                }
            }
        }
        return new long[]{ present, bits };
    }

    static Path ensure(String shape) throws IOException {
        Path file = Path.of("target/nulloverhead_" + shape + ".parquet");
        if (Files.exists(file) && Files.size(file) > 0) {
            return file;
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        Schema value = switch (shape) {
            case "required" -> SchemaBuilder.builder().doubleType();
            case "list_half" -> SchemaBuilder.array().items().nullable().doubleType();
            default -> SchemaBuilder.builder().nullable().doubleType();
        };
        Schema schema = SchemaBuilder.record("row").fields().name("v").type(value).noDefault().endRecord();
        Configuration conf = new Configuration();
        conf.set("parquet.writer.version", "v1");
        conf.setBoolean("parquet.avro.write-old-list-structure", false);
        Random rng = new Random(42);
        double walk = 100;
        long present = 0;
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                        new org.apache.hadoop.fs.Path(file.toAbsolutePath().toString()))
                .withSchema(schema).withConf(conf)
                .withCompressionCodec(CompressionCodecName.UNCOMPRESSED)
                .withDictionaryEncoding(false)
                .withWriteMode(ParquetFileWriter.Mode.OVERWRITE)
                .withPageWriteChecksumEnabled(false)
                .build()) {
            long rows = switch (shape) {
                case "optional_half" -> 2_000_000L;
                case "list_half" -> Long.MAX_VALUE;
                default -> 1_000_000L;
            };
            long elements = 0;
            for (long r = 0; r < rows && elements < 2_000_000L; r++) {
                GenericRecord record = new GenericData.Record(schema);
                if (shape.equals("list_half")) {
                    int length = 1 + rng.nextInt(9);
                    List<Double> list = new ArrayList<>(length);
                    for (int i = 0; i < length; i++) {
                        walk = Math.round((walk + rng.nextGaussian()) * 100) / 100.0;
                        boolean isNull = rng.nextBoolean();
                        list.add(isNull ? null : walk);
                        present += isNull ? 0 : 1;
                    }
                    elements += length;
                    record.put("v", list);
                }
                else {
                    walk = Math.round((walk + rng.nextGaussian()) * 100) / 100.0;
                    boolean isNull = shape.equals("optional_half") && rng.nextBoolean();
                    record.put("v", isNull ? null : walk);
                    present += isNull ? 0 : 1;
                }
                writer.write(record);
            }
        }
        System.out.printf("Generated %s: %,d present values, %,d bytes%n", file, present, Files.size(file));
        return file;
    }

    public static void main(String[] args) throws Exception {
        for (String shape : SHAPES) {
            Path file = ensure(shape);
            long[] r = scan(file, shape.startsWith("list") ? "v.list.element" : "v");
            System.out.printf("%s: %,d present values read%n", shape, r[0]);
        }
        if (Boolean.getBoolean("perf.gate")) {
            return;
        }
        OptionsBuilder opts = new OptionsBuilder();
        opts.include(NullOverheadProbe.class.getName())
                .warmupIterations(Integer.getInteger("perf.warmup", 6))
                .measurementIterations(Integer.getInteger("perf.meas", 5))
                .warmupTime(TimeValue.seconds(1)).measurementTime(TimeValue.seconds(1))
                .forks(1);
        System.getProperties().forEach((k, v) -> {
            if (((String) k).startsWith("perf.")) {
                opts.jvmArgsAppend("-D" + k + "=" + v);
            }
        });
        String prof = System.getProperty("perf.prof");
        if (prof != null && !prof.isBlank()) {
            int colon = prof.indexOf(':');
            if (colon < 0) {
                opts.addProfiler(prof);
            }
            else {
                opts.addProfiler(prof.substring(0, colon), prof.substring(colon + 1));
            }
        }
        new Runner(opts.build()).run();
    }
}
