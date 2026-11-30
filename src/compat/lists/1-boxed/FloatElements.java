/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.compat.lists;

import java.util.List;

import dev.hardwood.row.PqList;

/// The elements of a `FLOAT` list, as 1.0.0.Final to 1.1.0.CR1 return them: a `List<Float>`
/// with a null for a null element, unboxed here.
public final class FloatElements {

    private final List<Float> values;

    private FloatElements(List<Float> values) {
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
        return values.get(i) == null;
    }

    /// Element `i`, which must not be null.
    public float get(int i) {
        return values.get(i);
    }
}
