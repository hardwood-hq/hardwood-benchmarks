/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.compat.lists;

import dev.hardwood.row.PqBooleanList;
import dev.hardwood.row.PqList;

/// The elements of a `BOOLEAN` list, unboxed (`PqBooleanList`, 1.1.0.CR2 and later).
public final class BooleanElements {

    private final PqBooleanList values;

    private BooleanElements(PqBooleanList values) {
        this.values = values;
    }

    /// The elements of `list`.
    public static BooleanElements of(PqList list) {
        return new BooleanElements(list.booleans());
    }

    /// The number of elements.
    public int size() {
        return values.size();
    }

    /// Whether element `i` is null.
    public boolean isNull(int i) {
        return values.isNull(i);
    }

    /// Element `i`, which must not be null.
    public boolean get(int i) {
        return values.get(i);
    }
}
