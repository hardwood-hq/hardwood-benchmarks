/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.compat.lists;

import dev.hardwood.row.PqFloatList;
import dev.hardwood.row.PqList;

/// The elements of a `FLOAT` list, unboxed (`PqFloatList`, 1.1.0.CR2 and later).
public final class FloatElements {

    private final PqFloatList values;

    private FloatElements(PqFloatList values) {
        this.values = values;
    }

    /// The elements of `list`.
    public static FloatElements of(PqList list) {
        return new FloatElements(list.floats());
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
    public float get(int i) {
        return values.get(i);
    }
}
