/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.fixedlist;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;

import dev.hardwood.HardwoodContext;
import dev.hardwood.InputFile;
import dev.hardwood.benchmarks.Features;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.reader.ReaderConfig;

/// Opens a reader with the fixed-size-list fast path on or off, the way the Hardwood version on
/// the classpath switches it. From 1.1.0.CR2 (`fixed-list-fast-path-default`) the fast path is
/// always on, and the internal system property `hardwood.internal.fixedListFastPath`, read when a
/// reader opens, turns it off; before, the reader option `hardwood.fixed-list-fast-path` turns it
/// on. The difference is behaviour, not API, so the version decides rather than a compile.
///
/// A `-SNAPSHOT` of 1.1.0 counts as 1.1.0.CR2 or later, which a build of Hardwood main from before
/// the change is not. So that such a build fails rather than measuring the wrong path, every
/// reader opened here is checked against the mode asked for, through the reader's private
/// `fixedListFastPathEnabled`; a version without that field fails as well.
final class FastPathReaders {

    private static final boolean ON_BY_DEFAULT = Features.supported("fixed-list-fast-path-default");
    private static final String OFF_PROPERTY = "hardwood.internal.fixedListFastPath";
    private static final String OPTION = "hardwood.fixed-list-fast-path";
    private static final Field ENABLED = enabledField();

    private FastPathReaders() {
    }

    static ParquetFileReader open(Path path, HardwoodContext context, boolean fastPath) throws IOException {
        ParquetFileReader reader = openUnchecked(path, context, fastPath);
        boolean enabled;
        try {
            enabled = ENABLED.getBoolean(reader);
        }
        catch (IllegalAccessException e) {
            reader.close();
            throw new IllegalStateException("Cannot read ParquetFileReader.fixedListFastPathEnabled", e);
        }
        if (enabled != fastPath) {
            reader.close();
            throw new IllegalStateException("Asked for the fixed-size-list fast path "
                    + (fastPath ? "on" : "off") + ", but the reader has it " + (enabled ? "on" : "off")
                    + (ON_BY_DEFAULT ? " (taken as a Hardwood version with the fast path on by default,"
                            + " switched off by " + OFF_PROPERTY + ")"
                            : " (taken as a Hardwood version switching it by the option " + OPTION + ")"));
        }
        return reader;
    }

    private static ParquetFileReader openUnchecked(Path path, HardwoodContext context, boolean fastPath)
            throws IOException {
        if (!ON_BY_DEFAULT) {
            return ParquetFileReader.open(InputFile.of(path), context,
                    ReaderConfig.builder().option(OPTION, Boolean.toString(fastPath)).build());
        }
        if (fastPath) {
            return ParquetFileReader.open(InputFile.of(path), context);
        }
        System.setProperty(OFF_PROPERTY, "false");
        try {
            return ParquetFileReader.open(InputFile.of(path), context);
        }
        finally {
            System.clearProperty(OFF_PROPERTY);
        }
    }

    private static Field enabledField() {
        try {
            Field field = ParquetFileReader.class.getDeclaredField("fixedListFastPathEnabled");
            field.setAccessible(true);
            return field;
        }
        catch (NoSuchFieldException e) {
            throw new IllegalStateException("ParquetFileReader has no field fixedListFastPathEnabled, which"
                    + " FastPathReaders checks the fast path mode of each reader by", e);
        }
    }
}
