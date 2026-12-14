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
import java.time.YearMonth;

import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import dev.hardwood.benchmarks.TaxiDataDownloader;
import dev.hardwood.schema.FileSchema;

/// The taxi columns [WriteBenchmark#hardwoodColumnarTaxi] writes, loaded only for that contender.
@State(Scope.Benchmark)
public class TaxiWriteState {

    static final int ROWS = 1_000_000;
    static final YearMonth MONTH = YearMonth.of(2025, 1);

    TaxiColumns data;
    FileSchema schema;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        data = TaxiColumns.load(file(), ROWS);
        schema = data.schema();
    }

    /// The month's file, downloaded if it is not there yet.
    static Path file() throws IOException {
        return TaxiDataDownloader.ensure(MONTH, MONTH).getFirst();
    }
}
