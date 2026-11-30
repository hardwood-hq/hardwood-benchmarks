/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.compat.validity;

import dev.hardwood.Validity;
import dev.hardwood.reader.ColumnReader;

/// The leaf validity of a column reader's current batch, through `dev.hardwood.Validity` (1.1.0.Beta1 and later).
public final class LeafValidity {

    private final Validity validity;

    private LeafValidity(Validity validity) {
        this.validity = validity;
    }

    /// The leaf validity of `column`'s current batch.
    public static LeafValidity of(ColumnReader column) {
        return new LeafValidity(column.getLeafValidity());
    }

    /// Whether any value of the batch is null.
    public boolean hasNulls() {
        return validity.hasNulls();
    }

    /// Whether value `i` is null.
    public boolean isNull(int i) {
        return validity.isNull(i);
    }

    /// The batch's bitmap, bit `i` set when value `i` is present, or `null` when no value is null.
    public long[] words() {
        return validity.words();
    }
}
