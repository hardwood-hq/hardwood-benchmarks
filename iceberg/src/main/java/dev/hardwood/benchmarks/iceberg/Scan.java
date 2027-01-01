/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.iceberg;

import java.nio.file.Path;

import org.apache.hadoop.conf.Configuration;
import org.apache.iceberg.Table;
import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.hadoop.HadoopTables;

/// What a contender reads: a table, all of its columns, and the rows a filter keeps.
public enum Scan {

    /// A month of taxi trips.
    TAXI("taxi", Expressions.alwaysTrue()),
    /// 8,049 of the 3.5M trips, spread over the file.
    TAXI_FILTER("taxi", Expressions.greaterThan("fare_amount", 100.0)),
    /// TPC-H, with its decimals, dates and strings.
    LINEITEM("lineitem", Expressions.alwaysTrue()),
    /// Overture Maps places, with structs, lists and lists of structs. Their maps are all null.
    PLACES("places", Expressions.alwaysTrue()),
    /// The taxi trips with every 20th row deleted, by a deletion vector.
    DELETION_VECTOR("taxi_deletion_vector", Expressions.alwaysTrue()),
    /// The taxi trips with every other run of 100,000 rows deleted, by a deletion vector.
    DELETION_VECTOR_RUNS("taxi_deletion_vector_runs", Expressions.alwaysTrue()),
    /// The rows [#DELETION_VECTOR] returns, written without the deleted ones.
    REWRITTEN("taxi_rewritten", Expressions.alwaysTrue()),
    /// The rows [#DELETION_VECTOR_RUNS] returns, written without the deleted ones.
    REWRITTEN_RUNS("taxi_rewritten_runs", Expressions.alwaysTrue());

    private final String table;
    private final Expression filter;

    Scan(String table, Expression filter) {
        this.table = table;
        this.filter = filter;
    }

    Table load(Path tables) {
        return new HadoopTables(new Configuration()).load(tables.resolve(table).toString());
    }

    Expression filter() {
        return filter;
    }
}
