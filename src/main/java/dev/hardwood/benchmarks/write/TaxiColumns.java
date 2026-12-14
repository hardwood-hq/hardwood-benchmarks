/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.write;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import dev.hardwood.InputFile;
import dev.hardwood.benchmarks.compat.binary.BinaryWindows;
import dev.hardwood.benchmarks.compat.validity.LeafValidity;
import dev.hardwood.benchmarks.compat.writer.Writers;
import dev.hardwood.metadata.PhysicalType;
import dev.hardwood.metadata.RepetitionType;
import dev.hardwood.reader.ColumnReader;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.schema.ColumnSchema;
import dev.hardwood.schema.FileSchema;
import dev.hardwood.writer.ColumnBatch;

/// Every column of the last rows of one month of NYC taxi trips, held in memory in batches of
/// [#BATCH_ROWS], the form the column writer takes, with the source file's types, repetition and
/// annotations. The last rows are where the month's nulls are: in taxi 2025-01, five columns
/// are null together from row 2,935,077 on, so the last million rows hold about 540,000 such
/// rows after about 460,000 without nulls.
///
/// Written by [WriteBenchmark#hardwoodColumnarTaxi] in row groups of about 120,000 rows, the
/// columns take every path the writer has for a dictionary: `INT32` and `INT64` columns keep
/// one of 1 to about 250 entries, `DOUBLE` amounts one of 1 to about 10,000, a `BYTE_ARRAY` flag
/// one of up to 3; `INT64` timestamps keep one of 62,000 to 71,000 entries in the first row groups and
/// fall back to `PLAIN` in the later ones; and the five columns that turn null write their
/// all-null row groups without one.
final class TaxiColumns {

    static final int BATCH_ROWS = 4096;

    final ColumnSchema[] columns;
    /// `ints[column][batch]` for an `INT32` column, `null` for the others; likewise `longs`,
    /// `doubles` and `bytes`.
    final int[][][] ints;
    final long[][][] longs;
    final double[][][] doubles;
    final byte[][][][] bytes;
    /// `nulls[column][batch]`, `null` for a `REQUIRED` column.
    final boolean[][][] nulls;
    final int rows;

    private TaxiColumns(ColumnSchema[] columns, int[][][] ints, long[][][] longs, double[][][] doubles,
            byte[][][][] bytes, boolean[][][] nulls, int rows) {
        this.columns = columns;
        this.ints = ints;
        this.longs = longs;
        this.doubles = doubles;
        this.bytes = bytes;
        this.nulls = nulls;
        this.rows = rows;
    }

    /// Reads the last `maxRows` rows of every column of `file`.
    ///
    /// @throws IllegalArgumentException for a column of a type other than `INT32`, `INT64`,
    ///     `DOUBLE` or `BYTE_ARRAY`, or one that repeats
    static TaxiColumns load(Path file, int maxRows) throws IOException {
        try (ParquetFileReader reader = ParquetFileReader.open(InputFile.of(file))) {
            List<ColumnSchema> list = reader.getFileSchema().getColumns();
            ColumnSchema[] columns = list.toArray(new ColumnSchema[0]);
            long total = reader.getFileMetaData().numRows();
            int rows = Math.toIntExact(Math.min(maxRows, total));
            long skip = total - rows;
            int batches = (rows + BATCH_ROWS - 1) / BATCH_ROWS;
            int n = columns.length;
            int[][][] ints = new int[n][][];
            long[][][] longs = new long[n][][];
            double[][][] doubles = new double[n][][];
            byte[][][][] bytes = new byte[n][][][];
            boolean[][][] nulls = new boolean[n][][];
            for (int c = 0; c < n; c++) {
                ColumnSchema column = columns[c];
                if (column.repetitionType() == RepetitionType.REPEATED) {
                    throw new IllegalArgumentException("Column " + column.name() + " repeats");
                }
                boolean[] allNulls = new boolean[rows];
                switch (column.type()) {
                    case INT32 -> {
                        int[] all = new int[rows];
                        read(reader, column.name(), skip, allNulls, (r, i, b) -> all[r] = b.getInts()[i]);
                        ints[c] = new int[batches][];
                        for (int b = 0; b < batches; b++) {
                            ints[c][b] = Arrays.copyOfRange(all, from(b), to(b, rows));
                        }
                    }
                    case INT64 -> {
                        long[] all = new long[rows];
                        read(reader, column.name(), skip, allNulls, (r, i, b) -> all[r] = b.getLongs()[i]);
                        longs[c] = new long[batches][];
                        for (int b = 0; b < batches; b++) {
                            longs[c][b] = Arrays.copyOfRange(all, from(b), to(b, rows));
                        }
                    }
                    case DOUBLE -> {
                        double[] all = new double[rows];
                        read(reader, column.name(), skip, allNulls, (r, i, b) -> all[r] = b.getDoubles()[i]);
                        doubles[c] = new double[batches][];
                        for (int b = 0; b < batches; b++) {
                            doubles[c][b] = Arrays.copyOfRange(all, from(b), to(b, rows));
                        }
                    }
                    case BYTE_ARRAY -> {
                        byte[][] all = new byte[rows][];
                        readBytes(reader, column.name(), skip, all, allNulls);
                        bytes[c] = new byte[batches][][];
                        for (int b = 0; b < batches; b++) {
                            bytes[c][b] = Arrays.copyOfRange(all, from(b), to(b, rows));
                        }
                    }
                    default -> throw new IllegalArgumentException(
                            "Column " + column.name() + " is " + column.type() + ", which the fixture does not hold");
                }
                if (column.repetitionType() == RepetitionType.OPTIONAL) {
                    nulls[c] = new boolean[batches][];
                    for (int b = 0; b < batches; b++) {
                        nulls[c][b] = Arrays.copyOfRange(allNulls, from(b), to(b, rows));
                    }
                }
            }
            return new TaxiColumns(columns, ints, longs, doubles, bytes, nulls, rows);
        }
    }

    private static int from(int batch) {
        return batch * BATCH_ROWS;
    }

    private static int to(int batch, int rows) {
        return Math.min(rows, from(batch) + BATCH_ROWS);
    }

    /// Takes the present value `i` of the reader's current batch as row `row`.
    private interface Present {
        void take(int row, int i, ColumnReader batch);
    }

    /// Reads `name`, passes over its first `skip` rows, and takes the rest until `nulls` is full,
    /// marking each null row and handing each present one to `present`.
    private static void read(ParquetFileReader reader, String name, long skip, boolean[] nulls, Present present)
            throws IOException {
        int row = 0;
        long skipped = 0;
        try (ColumnReader column = reader.columnReader(name)) {
            while (row < nulls.length && column.nextBatch()) {
                int first = Math.toIntExact(Math.min(column.getValueCount(), skip - skipped));
                skipped += first;
                if (first == column.getValueCount()) {
                    continue;
                }
                LeafValidity validity = LeafValidity.of(column);
                int count = Math.min(column.getValueCount() - first, nulls.length - row);
                for (int i = first; i < first + count; i++) {
                    nulls[row] = validity.isNull(i);
                    if (!nulls[row]) {
                        present.take(row, i, column);
                    }
                    row++;
                }
            }
        }
        if (row < nulls.length) {
            throw new IllegalStateException("Column " + name + " ended after " + row + " of " + nulls.length + " rows");
        }
    }

    /// As [#read], for a `BYTE_ARRAY` column, whose absent values are empty arrays.
    private static void readBytes(ParquetFileReader reader, String name, long skip, byte[][] into, boolean[] nulls)
            throws IOException {
        byte[] absent = new byte[0];
        Arrays.fill(into, absent);
        read(reader, name, skip, nulls, (row, i, column) -> {
            BinaryWindows values = BinaryWindows.of(column);
            into[row] = Arrays.copyOfRange(values.buffer(i), values.start(i), values.end(i));
        });
    }

    int batchCount() {
        return (rows + BATCH_ROWS - 1) / BATCH_ROWS;
    }

    /// The source file's columns, each with its type, repetition and annotation.
    FileSchema schema() {
        FileSchema.Builder builder = FileSchema.builder("taxi");
        for (ColumnSchema column : columns) {
            if (column.logicalType() == null) {
                Writers.primitive(builder, column.name(), column.type(), column.repetitionType());
            }
            else {
                Writers.primitive(builder, column.name(), column.type(), column.repetitionType(), column.logicalType());
            }
        }
        return builder.build();
    }

    /// Puts batch `b` of every column into `batch`.
    void fill(ColumnBatch batch, int b) {
        for (int c = 0; c < columns.length; c++) {
            boolean[] absent = nulls[c] == null ? null : nulls[c][b];
            PhysicalType type = columns[c].type();
            if (type == PhysicalType.INT32) {
                if (absent == null) {
                    batch.ints(c, ints[c][b]);
                }
                else {
                    batch.ints(c, ints[c][b], absent);
                }
            }
            else if (type == PhysicalType.INT64) {
                if (absent == null) {
                    batch.longs(c, longs[c][b]);
                }
                else {
                    batch.longs(c, longs[c][b], absent);
                }
            }
            else if (type == PhysicalType.DOUBLE) {
                if (absent == null) {
                    batch.doubles(c, doubles[c][b]);
                }
                else {
                    batch.doubles(c, doubles[c][b], absent);
                }
            }
            else if (absent == null) {
                batch.bytes(c, bytes[c][b]);
            }
            else {
                batch.bytes(c, bytes[c][b], absent);
            }
        }
    }

    /// What a read of a file written from the columns has to reproduce: per column, its rows, an
    /// order-sensitive hash of its values in row order (a `DOUBLE` by its raw bits, a `BYTE_ARRAY`
    /// by `Arrays.hashCode`, a null as a value of its own) and its null count.
    Checksum checksum() {
        Checksum sum = new Checksum(columns.length);
        for (int c = 0; c < columns.length; c++) {
            for (int b = 0; b < batchCount(); b++) {
                int length = to(b, rows) - from(b);
                for (int i = 0; i < length; i++) {
                    boolean isNull = nulls[c] != null && nulls[c][b][i];
                    sum.add(c, isNull, isNull ? 0 : value(c, b, i));
                }
            }
        }
        return sum;
    }

    private long value(int c, int b, int i) {
        return switch (columns[c].type()) {
            case INT32 -> ints[c][b][i];
            case INT64 -> longs[c][b][i];
            case DOUBLE -> Double.doubleToRawLongBits(doubles[c][b][i]);
            default -> Arrays.hashCode(bytes[c][b][i]);
        };
    }

    /// Reads every column of `file`, a file written from columns of the same schema, into a
    /// [Checksum].
    static Checksum checksum(InputFile file, ColumnSchema[] columns) throws IOException {
        Checksum sum = new Checksum(columns.length);
        try (ParquetFileReader reader = ParquetFileReader.open(file)) {
            for (int c = 0; c < columns.length; c++) {
                int column = c;
                PhysicalType type = columns[c].type();
                try (ColumnReader values = reader.columnReader(columns[c].name())) {
                    while (values.nextBatch()) {
                        LeafValidity validity = LeafValidity.of(values);
                        BinaryWindows binary = type == PhysicalType.BYTE_ARRAY ? BinaryWindows.of(values) : null;
                        for (int i = 0; i < values.getValueCount(); i++) {
                            if (validity.isNull(i)) {
                                sum.add(column, true, 0);
                                continue;
                            }
                            long value = switch (type) {
                                case INT32 -> values.getInts()[i];
                                case INT64 -> values.getLongs()[i];
                                case DOUBLE -> Double.doubleToRawLongBits(values.getDoubles()[i]);
                                default -> Arrays.hashCode(
                                        Arrays.copyOfRange(binary.buffer(i), binary.start(i), binary.end(i)));
                            };
                            sum.add(column, false, value);
                        }
                    }
                }
            }
        }
        return sum;
    }

    /// Per column, its rows, a hash of its values in row order and the count of null ones.
    static final class Checksum {

        /// What a null adds to a column's hash, so that a null that moves changes it.
        private static final long NULL = 0x9E3779B97F4A7C15L;

        final long[] rows;
        final long[] hashes;
        final long[] nullCount;

        Checksum(int columns) {
            rows = new long[columns];
            hashes = new long[columns];
            nullCount = new long[columns];
        }

        void add(int column, boolean isNull, long value) {
            rows[column]++;
            if (isNull) {
                nullCount[column]++;
            }
            hashes[column] = 31 * hashes[column] + (isNull ? NULL : value);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Checksum that && Arrays.equals(rows, that.rows)
                    && Arrays.equals(hashes, that.hashes) && Arrays.equals(nullCount, that.nullCount);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(hashes) * 31 + Arrays.hashCode(nullCount);
        }

        @Override
        public String toString() {
            return "rows=" + Arrays.toString(rows) + " hashes=" + Arrays.toString(hashes)
                    + " nulls=" + Arrays.toString(nullCount);
        }
    }
}
