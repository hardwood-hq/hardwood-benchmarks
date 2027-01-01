/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.iceberg;

import java.io.IOException;
import java.time.YearMonth;
import java.util.Map;
import java.util.function.LongPredicate;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.Path;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.Files;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.RowDelta;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.data.GenericFileWriterFactory;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.data.parquet.GenericParquetReaders;
import org.apache.iceberg.deletes.BaseDVFileWriter;
import org.apache.iceberg.deletes.DVFileWriter;
import org.apache.iceberg.hadoop.HadoopTables;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.DataWriter;
import org.apache.iceberg.io.OutputFileFactory;
import org.apache.iceberg.mapping.MappingUtil;
import org.apache.iceberg.parquet.Parquet;
import org.apache.iceberg.parquet.ParquetSchemaUtil;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.util.HadoopInputFile;

import dev.hardwood.benchmarks.TaxiDataDownloader;
import dev.hardwood.benchmarks.nested.OvertureMapsDownloader;

/// Writes the benchmark's tables with Iceberg, at its default settings, one data file each:
/// `IcebergTables <lineitem file>`, with the taxi month and the Overture places downloaded where they
/// are missing. Without an argument it only downloads them. The tables with deletes share the data file of `taxi`.
public final class IcebergTables {

    static final java.nio.file.Path DIR = java.nio.file.Path.of("target/iceberg-tables").toAbsolutePath();
    static final java.nio.file.Path PLACES =
            java.nio.file.Path.of("target/overture-maps-data/overture_places.zstd.parquet");
    /// Of 4.6M, for a scan about as long as the others.
    private static final long PLACES_ROWS = 300_000;
    private static final YearMonth MONTH = YearMonth.of(2025, 1);

    private final HadoopTables tables = new HadoopTables(new Configuration());
    private final String warehouse;

    private IcebergTables(String warehouse) {
        this.warehouse = warehouse;
    }

    public static void main(String[] args) throws IOException {
        String month = TaxiDataDownloader.ensure(MONTH, MONTH).get(0).toString();
        String places = OvertureMapsDownloader.ensure(PLACES).toString();
        if (args.length == 0) {
            return;
        }
        IcebergTables tables = new IcebergTables(DIR.toString());
        LongPredicate none = row -> false;
        LongPredicate every20th = row -> row % 20 == 3;
        LongPredicate runs = row -> row / 100_000 % 2 == 1;
        tables.write("lineitem", args[0], none);
        tables.write("places", places, none, PLACES_ROWS);
        DataFile taxi = tables.write("taxi", month, none);
        tables.write("taxi_rewritten", month, every20th);
        tables.write("taxi_rewritten_runs", month, runs);

        tables.deleteByVector("taxi_deletion_vector", taxi, every20th);
        tables.deleteByVector("taxi_deletion_vector_runs", taxi, runs);
    }

    private DataFile write(String name, String source, LongPredicate deleted) throws IOException {
        return write(name, source, deleted, Long.MAX_VALUE);
    }

    /// A table of the first `rows` rows of `source`, a Parquet file, without the `deleted` ones.
    private DataFile write(String name, String source, LongPredicate deleted, long rows) throws IOException {
        Schema schema;
        try (ParquetFileReader reader = ParquetFileReader.open(HadoopInputFile.fromPath(new Path(source), new Configuration()))) {
            schema = ParquetSchemaUtil.convert(ParquetSchemaUtil.addFallbackIds(reader.getFooter().getFileMetaData().getSchema()));
        }
        Table table = create(name, schema, 2);
        DataWriter<Record> writer = new GenericFileWriterFactory.Builder(table).build()
                .newDataWriter(files(table, FileFormat.PARQUET).newOutputFile(), table.spec(), null);
        try (writer;
                CloseableIterable<Record> records = Parquet.read(Files.localInput(source)).project(table.schema())
                        .withNameMapping(MappingUtil.create(table.schema()))
                        .createReaderFunc(file -> GenericParquetReaders.buildReader(table.schema(), file))
                        .reuseContainers().build()) {
            long row = 0;
            for (Record record : records) {
                if (row == rows) {
                    break;
                }
                if (!deleted.test(row++)) {
                    writer.write(record);
                }
            }
        }
        DataFile file = writer.toDataFile();
        table.newAppend().appendFile(file).commit();
        System.out.println(name + ": " + file.recordCount() + " rows, " + file.fileSizeInBytes() + " bytes, "
                + file.splitOffsets().size() + " row groups");
        return file;
    }

    /// A table of `file`, another table's.
    private Table share(String name, DataFile file) {
        Table table = create(name, tables.load(warehouse + "/taxi").schema(), 3);
        table.newAppend().appendFile(file).commit();
        return table;
    }

    private Table create(String name, Schema schema, int formatVersion) {
        return tables.create(schema, PartitionSpec.unpartitioned(),
                Map.of("format-version", Integer.toString(formatVersion)), warehouse + "/" + name);
    }

    private void deleteByVector(String name, DataFile file, LongPredicate deleted) throws IOException {
        Table table = share(name, file);
        DVFileWriter writer = new BaseDVFileWriter(files(table, FileFormat.PUFFIN), path -> null);
        try (writer) {
            for (long row = 0; row < file.recordCount(); row++) {
                if (deleted.test(row)) {
                    writer.delete(file.location(), row, table.spec(), null);
                }
            }
        }
        RowDelta delta = table.newRowDelta();
        writer.result().deleteFiles().forEach(delta::addDeletes);
        delta.commit();
    }

    private static OutputFileFactory files(Table table, FileFormat format) {
        return OutputFileFactory.builderFor(table, 0, 0).format(format).build();
    }
}
