/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;

/// Generates a nullable-scan benchmark file: three optional fixed-width columns, each null in a
/// given percentage of rows drawn independently per row and column, so nulls and values
/// alternate in short random runs within every page:
///
/// - `plain`, `DOUBLE`, `PLAIN` without a dictionary;
/// - `split`, `DOUBLE`, `BYTE_STREAM_SPLIT`;
/// - `dict`, `INT64`, dictionary-encoded, 1,000 distinct values.
///
/// The doubles are a seeded random walk rounded to two decimals. Written by parquet-java with
/// `V1` pages, uncompressed, so a read's time is page decoding rather than decompression.
public final class NullableFileGenerator {

    static final String[] COLUMNS = { "plain", "split", "dict" };
    private static final int DISTINCT = 1_000;

    private NullableFileGenerator() {
    }

    /// The file of `rows` rows with `nullPercent` % nulls per column.
    static Path file(long rows, int nullPercent) {
        return Path.of("target/nullable_scan_" + rows + "_" + nullPercent + ".parquet");
    }

    /// Writes the file if it is not already present. Cached across runs, keyed on the path.
    static Path ensure(long rows, int nullPercent) throws IOException {
        Path file = file(rows, nullPercent);
        if (Files.exists(file) && Files.size(file) > 0) {
            return file;
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        System.out.printf("Generating %,d-row file with %d %% nulls at %s...%n", rows, nullPercent, file);

        Schema schema = SchemaBuilder.record("row").fields()
                .optionalDouble("plain")
                .optionalDouble("split")
                .optionalLong("dict")
                .endRecord();

        Configuration conf = new Configuration();
        conf.set("parquet.writer.version", "v1");
        org.apache.hadoop.fs.Path hPath = new org.apache.hadoop.fs.Path(file.toAbsolutePath().toString());

        Random rng = new Random(42);
        double plain = 100;
        double split = 100;
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(hPath)
                .withSchema(schema)
                .withConf(conf)
                .withCompressionCodec(CompressionCodecName.UNCOMPRESSED)
                .withDictionaryEncoding(false)
                .withDictionaryEncoding("dict", true)
                .withByteStreamSplitEncoding("split", true)
                .withWriteMode(ParquetFileWriter.Mode.OVERWRITE)
                .withPageWriteChecksumEnabled(false)
                .build()) {
            for (long i = 0; i < rows; i++) {
                plain = walk(rng, plain);
                split = walk(rng, split);
                GenericRecord record = new GenericData.Record(schema);
                record.put("plain", isNull(rng, nullPercent) ? null : plain);
                record.put("split", isNull(rng, nullPercent) ? null : split);
                record.put("dict", isNull(rng, nullPercent) ? null : (long) rng.nextInt(DISTINCT) * 7919);
                writer.write(record);
            }
        }
        System.out.printf("Generated %s (%,d MB)%n", file, Files.size(file) / 1_000_000);
        return file;
    }

    private static boolean isNull(Random rng, int nullPercent) {
        return rng.nextInt(100) < nullPercent;
    }

    private static double walk(Random rng, double previous) {
        return Math.round((previous + rng.nextGaussian()) * 100) / 100.0;
    }
}
