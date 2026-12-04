/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.mixed;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.avro.AvroWriteSupport;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;

/// Generates the mixed-read benchmark file, one top-level column beside a struct and a list:
///
/// - `id`, required `INT64`, uniform random, so `id > 0` keeps about half the rows and no
///   statistics prune it;
/// - `address`, an optional struct of `city` (optional `INT32`, below 10,000) and `zip`
///   (required `INT32`), null in about one row in a hundred, and `city` null in about one of
///   a hundred of the others, so `address.city` carries definition levels;
/// - `tags`, a required list of one to eight required `INT32` below 1,000;
/// - `code`, an optional `INT32` holding the row's `address.city`: null where `address` or
///   `city` is, so a top-level column carries the same values as the struct's leaf.
///
/// Written by parquet-java with `V1` pages, uncompressed and without a dictionary, so every
/// column is `PLAIN` and a read's time is the reader's rather than decompression or decoding.
public final class MixedReadFileGenerator {

    private MixedReadFileGenerator() {
    }

    /// The file of `rows` rows.
    static Path file(long rows) {
        return Path.of("target/mixed_read_" + rows + "_with_code.parquet");
    }

    /// Writes the file if it is not already present. Cached across runs, keyed on the path.
    static Path ensure(long rows) throws IOException {
        Path file = file(rows);
        if (Files.exists(file) && Files.size(file) > 0) {
            return file;
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        System.out.printf("Generating %,d-row mixed-read file at %s...%n", rows, file);

        Schema address = SchemaBuilder.record("address").fields()
                .optionalInt("city")
                .requiredInt("zip")
                .endRecord();
        Schema schema = SchemaBuilder.record("row").fields()
                .requiredLong("id")
                .name("address").type().unionOf().nullType().and().type(address).endUnion().nullDefault()
                .name("tags").type(Schema.createArray(Schema.create(Schema.Type.INT))).noDefault()
                .optionalInt("code")
                .endRecord();

        Configuration conf = new Configuration();
        conf.set("parquet.writer.version", "v1");
        // Lists in the 3-level layout.
        conf.setBoolean(AvroWriteSupport.WRITE_OLD_LIST_STRUCTURE, false);
        org.apache.hadoop.fs.Path hPath = new org.apache.hadoop.fs.Path(file.toAbsolutePath().toString());

        Random rng = new Random(42);
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(hPath)
                .withSchema(schema)
                .withConf(conf)
                .withCompressionCodec(CompressionCodecName.UNCOMPRESSED)
                .withDictionaryEncoding(false)
                .withWriteMode(ParquetFileWriter.Mode.OVERWRITE)
                .withPageWriteChecksumEnabled(false)
                .build()) {
            for (long i = 0; i < rows; i++) {
                GenericRecord record = new GenericData.Record(schema);
                record.put("id", rng.nextLong());
                Integer city = null;
                if (rng.nextInt(100) != 0) {
                    GenericRecord addressRecord = new GenericData.Record(address);
                    city = rng.nextInt(100) != 0 ? rng.nextInt(10_000) : null;
                    addressRecord.put("city", city);
                    addressRecord.put("zip", rng.nextInt(100_000));
                    record.put("address", addressRecord);
                }
                int tagCount = 1 + rng.nextInt(8);
                List<Integer> tags = new ArrayList<>(tagCount);
                for (int t = 0; t < tagCount; t++) {
                    tags.add(rng.nextInt(1_000));
                }
                record.put("tags", tags);
                record.put("code", city);
                writer.write(record);
            }
        }
        System.out.printf("Generated %s (%,d MB)%n", file, Files.size(file) / 1_000_000);
        return file;
    }
}
