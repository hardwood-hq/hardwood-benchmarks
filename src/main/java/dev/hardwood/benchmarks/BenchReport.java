/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Pattern;

import dev.hardwood.reader.ColumnReader;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.util.HadoopInputFile;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.hadoop.metadata.ParquetMetadata;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.NoBenchmarksException;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/// Derives and prints throughput (M rows/s, MB/s) from JMH average-time results.
///
/// JMH reports `ms/op` only. For a **full-scan** benchmark every contender
/// processes the same rows and bytes, so throughput is just `rows ÷ time` and
/// `bytes ÷ time` over a shared denominator. Here `bytes` is the **on-disk
/// (compressed) file size** ([#totalBytes(List)]), so `MB/s` is a full-scan read
/// rate over the bytes actually pulled from storage — not a decode rate over the
/// uncompressed payload, and honest only because a full scan touches every column.
/// (Filtered scans are not full scans — their honest denominators are rows-returned
/// and surviving-page bytes — so they are reported as `ms/op` and not handled here.)
public final class BenchReport {

    private BenchReport() {
    }

    /// JMH `include` regex scoping a run to `benchmark`'s own class. `-Dperf.include`,
    /// when set, narrows the selection to matching methods *within* that class
    /// rather than selecting across classes, so a benchmark's `main()` never runs
    /// another benchmark's methods (every benchmark class is on the shared classpath).
    ///
    /// The user pattern is wrapped in a non-capturing group so a top-level
    /// alternation stays scoped to the class: without it, `--include "a|b"` would
    /// bind as `(class…a)|(b…)` and the second branch would match the same method
    /// in *another* benchmark class on the classpath.
    public static String includePattern(Class<?> benchmark) {
        String scope = benchmark.getName();
        String narrow = System.getProperty("perf.include");
        if (narrow == null || narrow.isBlank()) {
            return scope;
        }
        return scope + "\\..*(?:" + narrow + ").*";
    }

    /// Runs `opts` through JMH and returns the results of every contender it selects. The
    /// contenders `-Dperf.warmupFor` names, as space-separated `method=iterations` pairs, warm up
    /// for their own number of iterations; every other contender warms up as `opts` says. Each
    /// such group is a JMH run of its own in this JVM, so a contender that takes longer to settle
    /// does not lengthen the warmup of the rest. A group the run's `-Dperf.include` leaves empty
    /// is skipped; a run that selects no contender at all fails as JMH's own run would.
    ///
    /// @throws IllegalArgumentException if `-Dperf.warmupFor` is malformed or names a method that
    ///         is not one of `benchmark`'s benchmark methods
    public static Collection<RunResult> run(ChainedOptionsBuilder opts, Class<?> benchmark) throws RunnerException {
        Options options = opts.build();
        Map<String, Integer> warmups = warmupOverrides(benchmark, System.getProperty("perf.warmupFor"));
        if (warmups.isEmpty()) {
            return new Runner(options).run();
        }
        String scope = Pattern.quote(benchmark.getName()) + "\\.";
        ChainedOptionsBuilder rest = new OptionsBuilder().parent(options);
        for (String method : warmups.keySet()) {
            rest.exclude(scope + Pattern.quote(method) + "$");
        }
        List<RunResult> results = new ArrayList<>(runSelected(rest.build()));
        for (Map.Entry<String, Integer> warmup : warmups.entrySet()) {
            Options one = new OptionsBuilder().parent(options)
                    .exclude(scope + "(?!" + Pattern.quote(warmup.getKey()) + "$)")
                    .warmupIterations(warmup.getValue())
                    .build();
            results.addAll(runSelected(one));
        }
        if (results.isEmpty()) {
            throw new NoBenchmarksException();
        }
        return results;
    }

    /// The results of `options`' run, none when it selects no benchmark.
    private static Collection<RunResult> runSelected(Options options) throws RunnerException {
        try {
            return new Runner(options).run();
        }
        catch (NoBenchmarksException e) {
            return List.of();
        }
    }

    /// `spec`'s `method=iterations` pairs, in their order, each method checked against
    /// `benchmark`'s benchmark methods; none for a null or blank `spec`.
    static Map<String, Integer> warmupOverrides(Class<?> benchmark, String spec) {
        Map<String, Integer> warmups = new LinkedHashMap<>();
        if (spec == null || spec.isBlank()) {
            return warmups;
        }
        Set<String> methods = new HashSet<>();
        for (Method method : benchmark.getMethods()) {
            if (method.isAnnotationPresent(Benchmark.class)) {
                methods.add(method.getName());
            }
        }
        for (String pair : spec.trim().split("\\s+")) {
            int eq = pair.indexOf('=');
            String method = eq > 0 ? pair.substring(0, eq) : "";
            if (!methods.contains(method)) {
                throw new IllegalArgumentException(String.format(
                        "perf.warmupFor: '%s' does not name a benchmark method of %s as method=iterations",
                        pair, benchmark.getSimpleName()));
            }
            int iterations;
            try {
                iterations = Integer.parseInt(pair.substring(eq + 1));
            }
            catch (NumberFormatException e) {
                iterations = -1;
            }
            if (iterations < 0) {
                throw new IllegalArgumentException(String.format(
                        "perf.warmupFor: '%s' gives no non-negative iteration count", pair));
            }
            if (warmups.put(method, iterations) != null) {
                throw new IllegalArgumentException(String.format("perf.warmupFor: %s is named twice", method));
            }
        }
        return warmups;
    }

    /// Total record count across the given Parquet files, read from their footers.
    public static long totalRows(List<Path> files) throws IOException {
        Configuration conf = new Configuration();
        long rows = 0;
        for (Path file : files) {
            org.apache.hadoop.fs.Path hadoopPath =
                    new org.apache.hadoop.fs.Path(file.toAbsolutePath().toString());
            try (ParquetFileReader reader = ParquetFileReader.open(
                    HadoopInputFile.fromPath(hadoopPath, conf))) {
                rows += reader.getRecordCount();
            }
        }
        return rows;
    }

    /// Total on-disk size of the given files.
    public static long totalBytes(List<Path> files) throws IOException {
        long bytes = 0;
        for (Path file : files) {
            bytes += Files.size(file);
        }
        return bytes;
    }

    /// Records the run's dataset parameters — record count, on-disk size, the JVM,
    /// and (for a date-windowed dataset) the window label — so the chart generator
    /// reads them from the run itself rather than from CLI flags or back-computed
    /// throughput. Echoes them to stdout and writes the meta sidecar via
    /// [#writeMeta(String...)] (which also records `java` and `hardwood`).
    public static void writeRunParams(long rows, long bytes, String window) {
        if (window == null || window.isBlank()) {
            printAndWriteRunParams(rows, bytes, null);
        }
        else {
            printAndWriteRunParams(rows, bytes, window, "window", window);
        }
    }

    /// As [#writeRunParams(long,long,String)], for a dataset described by key/value
    /// details rather than a date window — for example the Overture release a
    /// nested run resolved (`release`, `2026-08-19.0`) plus its schema composition.
    /// All pairs reach the meta sidecar; the first is echoed in the stdout line.
    public static void writeRunParams(long rows, long bytes, String detailKey, String detailValue,
            String... morePairs) {
        if (detailKey == null || detailKey.isBlank() || detailValue == null || detailValue.isBlank()) {
            printAndWriteRunParams(rows, bytes, null, morePairs);
            return;
        }
        String[] pairs = new String[2 + morePairs.length];
        pairs[0] = detailKey;
        pairs[1] = detailValue;
        System.arraycopy(morePairs, 0, pairs, 2, morePairs.length);
        printAndWriteRunParams(rows, bytes, detailKey + " " + detailValue, pairs);
    }

    /// The leaf composition of `files`, as meta pairs: `leaves` (the number of
    /// leaf columns in the schema) and `stringBytesPct` (the share of compressed
    /// bytes held by `STRING`-annotated columns, one decimal). A record-reading
    /// benchmark's time is spent where the bytes are, so a run that records this
    /// says what its workload actually exercises — a schema that is nested in
    /// shape can still be dominated by string decode.
    public static String[] leafComposition(List<Path> files) throws IOException {
        Configuration conf = new Configuration();
        long stringBytes = 0;
        long totalBytes = 0;
        int leaves = 0;
        for (Path file : files) {
            org.apache.hadoop.fs.Path hadoopPath =
                    new org.apache.hadoop.fs.Path(file.toAbsolutePath().toString());
            try (ParquetFileReader reader = ParquetFileReader.open(
                    HadoopInputFile.fromPath(hadoopPath, conf))) {
                ParquetMetadata footer = reader.getFooter();
                leaves = Math.max(leaves, footer.getFileMetaData().getSchema().getColumns().size());
                for (BlockMetaData block : footer.getBlocks()) {
                    for (ColumnChunkMetaData column : block.getColumns()) {
                        long size = column.getTotalSize();
                        totalBytes += size;
                        if (column.getPrimitiveType().getLogicalTypeAnnotation()
                                instanceof LogicalTypeAnnotation.StringLogicalTypeAnnotation) {
                            stringBytes += size;
                        }
                    }
                }
            }
        }
        double pct = totalBytes == 0 ? 0.0 : 100.0 * stringBytes / totalBytes;
        return new String[] {"leaves", Integer.toString(leaves),
                "stringBytesPct", String.format("%.1f", pct)};
    }

    /// Echo the run parameters and write them to the meta sidecar. `suffix`, when
    /// non-null, is appended to the stdout line in parentheses; `extraPairs` are
    /// appended to the `rows` and `bytes` keys in the sidecar.
    private static void printAndWriteRunParams(long rows, long bytes, String suffix, String... extraPairs) {
        double mb = bytes / 1_000_000.0;
        System.out.printf("Run params: %,d rows, %,.1f MB, %s, Hardwood %s%s%n",
                rows, mb, javaVersion(), hardwoodVersion(),
                suffix == null ? "" : " (" + suffix + ")");

        String[] pairs = new String[4 + extraPairs.length];
        pairs[0] = "rows";
        pairs[1] = Long.toString(rows);
        pairs[2] = "bytes";
        pairs[3] = Long.toString(bytes);
        System.arraycopy(extraPairs, 0, pairs, 4, extraPairs.length);
        writeMeta(pairs);
    }

    /// The files the run's contenders read, by contender; "" holds the run's own.
    private static final Map<String, List<Path>> FIXTURES = new LinkedHashMap<>();

    /// Declares the files every contender of the run reads, or loads its input from; none for a
    /// benchmark whose input is generated in memory. [#writeMeta(String...)] records them as
    /// `fixture`, each by file name and size, and a regression run keys a contender's series on
    /// them, so a changed fixture starts a new series. Call before the meta is written.
    public static void fixture(Path... files) {
        FIXTURES.put("", List.of(files));
    }

    /// Declares the files `contender` reads in place of the run's own, recorded as
    /// `fixture.<contender>`. `contender` is a method name, or a method with its parameter values
    /// as `[value]` suffixes in the order of the parameters' names, as the results files name it.
    public static void fixture(String contender, List<Path> files) {
        FIXTURES.put(contender, List.copyOf(files));
    }

    /// As [#fixture(String,List)].
    public static void fixture(String contender, Path... files) {
        fixture(contender, List.of(files));
    }

    /// The declared fixtures as meta lines: `fixture[.<contender>]\t<name>:<bytes>,...`.
    private static String fixtureLines() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<Path>> e : FIXTURES.entrySet()) {
            sb.append(e.getKey().isEmpty() ? "fixture" : "fixture." + e.getKey()).append('\t');
            for (int i = 0; i < e.getValue().size(); i++) {
                Path file = e.getValue().get(i);
                try {
                    sb.append(i == 0 ? "" : ",").append(file.getFileName()).append(':').append(Files.size(file));
                }
                catch (IOException ex) {
                    throw new UncheckedIOException("Cannot size fixture " + file, ex);
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /// Writes the run's meta sidecar next to the `-Dperf.results` file
    /// (`bench-throughput-<X>.tsv` → `bench-meta-<X>.tsv`), one `key\tvalue` per
    /// line: the given benchmark-specific `pairs` (`key, value, key, value, …`), the
    /// fixtures declared through [#fixture(Path...)], then `java` and the resolved
    /// `hardwood` build. Centralising the JVM
    /// and Hardwood-SHA capture here means every benchmark's meta records them, so
    /// no per-benchmark writer can drift and drop a field. No-op when
    /// `-Dperf.results` is unset or is not the conventional `bench-throughput-` path.
    public static void writeMeta(String... pairs) {
        String metaPath = metaPath();
        if (metaPath == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            sb.append(pairs[i]).append('\t').append(pairs[i + 1]).append('\n');
        }
        sb.append(fixtureLines());
        sb.append("java\t").append(javaVersion()).append('\n');
        sb.append("hardwood\t").append(hardwoodVersion()).append('\n');
        sb.append("simd\t").append(simdStatus()).append('\n');
        sb.append("threads\t").append(BenchContext.recordedThreads()).append('\n');
        try {
            Files.writeString(Path.of(metaPath), sb.toString());
        }
        catch (IOException e) {
            System.err.println("Could not write run params to " + metaPath + ": " + e);
        }
    }

    /// The `bench-meta-<X>.tsv` sidecar path derived from `-Dperf.results`, or
    /// `null` when it is unset or not the conventional `bench-throughput-` path
    /// (in which case the meta write is skipped rather than risking a clobber).
    private static String metaPath() {
        String resultsPath = System.getProperty("perf.results");
        if (resultsPath == null || resultsPath.isBlank()) {
            return null;
        }
        String metaPath = resultsPath.replace("bench-throughput-", "bench-meta-");
        return metaPath.equals(resultsPath) ? null : metaPath;
    }

    /// The Vector API status of the JVM the run executed in, recorded so a
    /// published number says whether Hardwood's vectorized paths were engaged.
    /// Hardwood engages them only when the incubating module is resolved
    /// (`--add-modules jdk.incubator.vector`) and the preferred `int` species is
    /// at least 4 lanes wide; the run scripts do not pass that flag, so a run
    /// records `scalar` unless the flag came from the environment.
    ///
    /// Probed from the JVM rather than read off Hardwood, which keeps this out of
    /// `dev.hardwood.internal`. The strings match the ones Hardwood logs
    /// (`scalar`, `simd-512bit`) so the sidecar and the run log read alike.
    private static String simdStatus() {
        if (ModuleLayer.boot().findModule("jdk.incubator.vector").isEmpty()) {
            return "scalar";
        }
        try {
            Class<?> speciesType = Class.forName("jdk.incubator.vector.VectorSpecies");
            Object preferred = Class.forName("jdk.incubator.vector.IntVector")
                    .getField("SPECIES_PREFERRED").get(null);
            int lanes = (int) speciesType.getMethod("length").invoke(preferred);
            int bits = (int) speciesType.getMethod("vectorBitSize").invoke(preferred);
            return lanes >= 4 ? "simd-" + bits + "bit" : "scalar";
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return "scalar";
        }
    }

    private static String javaVersion() {
        return "Java " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vendor") + ")";
    }

    /// The resolved `hardwood-core` build as `<version> (<git-sha>)`, read from the
    /// jar's `META-INF/MANIFEST.MF` — `Implementation-Version` and
    /// `Implementation-Build`, the latter stamped by the Hardwood build from
    /// `git rev-parse`. This is the authoritative record of which commit a run
    /// measured, since the dependency is a floating `-SNAPSHOT`. Returns `unknown`
    /// when core is on the classpath as loose classes rather than a jar.
    private static String hardwoodVersion() {
        URL classUrl = ColumnReader.class.getResource(ColumnReader.class.getSimpleName() + ".class");
        if (classUrl == null || !"jar".equals(classUrl.getProtocol())) {
            return "unknown";
        }
        String jarRef = classUrl.toString();
        String manifestUrl = jarRef.substring(0, jarRef.lastIndexOf('!') + 1) + "/META-INF/MANIFEST.MF";
        try (InputStream in = URI.create(manifestUrl).toURL().openStream()) {
            Attributes attrs = new Manifest(in).getMainAttributes();
            String version = attrs.getValue("Implementation-Version");
            String build = attrs.getValue("Implementation-Build");
            if (version == null && build == null) {
                return "unknown";
            }
            return version + " (" + build + ")";
        } catch (IOException e) {
            return "unknown";
        }
    }

    /// Prints a throughput table for the full-scan results of `benchmark`, which
    /// all share `rows`/`bytes`. Results from other benchmark classes (e.g. when
    /// a cross-class `-Dperf.include` regex pulls them in) are skipped — their
    /// denominator would differ.
    public static void printFullScanThroughput(Collection<RunResult> results,
            Class<?> benchmark, long rows, long bytes) {
        String prefix = benchmark.getName() + ".";
        double mb = bytes / 1_000_000.0;
        System.out.println();
        System.out.println("=== Throughput (derived: rows / avg time, bytes / avg time) ===");
        System.out.printf("    dataset: %,d rows, %,.1f MB%n", rows, mb);
        System.out.println("    MB/s = on-disk (compressed) bytes / time — a full-scan read rate, not a decode rate.");
        System.out.printf("    %-44s %10s %12s %10s%n", "Benchmark", "ms/op", "M rows/s", "MB/s disk");
        for (RunResult result : results) {
            String fullName = result.getParams().getBenchmark();
            if (!fullName.startsWith(prefix)) {
                continue;
            }
            double ms = result.getPrimaryResult().getScore();
            double seconds = ms / 1000.0;
            System.out.printf("    %-44s %10.1f %12.2f %10.0f%n",
                    fullName.substring(prefix.length()), ms, rows / seconds / 1_000_000.0, mb / seconds);
        }
    }

    /// Append the same per-contender throughput to the machine-readable TSV at
    /// `-Dperf.results` (one row per contender), tagged with the `-Dperf.pass`
    /// (`unpinned` / `pinned`). No-op when `-Dperf.results` is unset. The two
    /// passes append to the same file so a chart tool can pivot contender ×
    /// {default, 1-core}. Columns: `pass benchmark contender ms_per_op
    /// m_rows_per_s mb_per_s`.
    public static void appendThroughputTsv(Collection<RunResult> results,
            Class<?> benchmark, long rows, long bytes) {
        String resultsPath = System.getProperty("perf.results");
        if (resultsPath == null || resultsPath.isBlank()) {
            return;
        }
        String pass = System.getProperty("perf.pass", "default");
        String prefix = benchmark.getName() + ".";
        double mb = bytes / 1_000_000.0;
        StringBuilder sb = new StringBuilder();
        for (RunResult result : results) {
            String fullName = result.getParams().getBenchmark();
            if (!fullName.startsWith(prefix)) {
                continue;
            }
            double ms = result.getPrimaryResult().getScore();
            double seconds = ms / 1000.0;
            sb.append(pass).append('\t')
                    .append(benchmark.getSimpleName()).append('\t')
                    .append(fullName.substring(prefix.length())).append('\t')
                    .append(String.format("%.3f", ms)).append('\t')
                    .append(String.format("%.3f", rows / seconds / 1_000_000.0)).append('\t')
                    .append(String.format("%.1f", mb / seconds)).append('\n');
        }
        try {
            Files.writeString(Path.of(resultsPath), sb.toString(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("Could not append results to " + resultsPath + ": " + e);
        }
    }

    /// Append per-contender **ms/op** to the TSV at `-Dperf.results`, tagged with
    /// the `-Dperf.pass`. The `m_rows_per_s`/`mb_per_s` columns are written as `-`
    /// because this path serves benches whose throughput denominator is not the
    /// footer's records/on-disk-bytes: the filtered scan's honest denominator is
    /// selectivity-dependent (rows-returned / surviving-page bytes), and the
    /// fixed-size-list scan measures leaf **values** (constant across the `k`-sweep,
    /// whereas the record count is `values / k` and so varies with `k`). Those
    /// benches record their own denominator in the meta sidecar and derive
    /// throughput in their chart generator; the runner renders a lower-is-better
    /// ms/op chart. JMH params (e.g. `selectivity`, `k`) are folded into the
    /// contender label, one row per (method, params) combination. No-op when
    /// `-Dperf.results` is unset.
    public static void appendMsPerOpTsv(Collection<RunResult> results, Class<?> benchmark) {
        String resultsPath = System.getProperty("perf.results");
        if (resultsPath == null || resultsPath.isBlank()) {
            return;
        }
        String pass = System.getProperty("perf.pass", "default");
        String prefix = benchmark.getName() + ".";
        StringBuilder sb = new StringBuilder();
        for (RunResult result : results) {
            String fullName = result.getParams().getBenchmark();
            if (!fullName.startsWith(prefix)) {
                continue;
            }
            StringBuilder contender = new StringBuilder(fullName.substring(prefix.length()));
            for (String key : result.getParams().getParamsKeys()) {
                contender.append('[').append(result.getParams().getParam(key)).append(']');
            }
            double ms = result.getPrimaryResult().getScore();
            sb.append(pass).append('\t')
                    .append(benchmark.getSimpleName()).append('\t')
                    .append(contender).append('\t')
                    .append(String.format("%.3f", ms)).append('\t')
                    .append('-').append('\t')
                    .append('-').append('\n');
        }
        try {
            Files.writeString(Path.of(resultsPath), sb.toString(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("Could not append results to " + resultsPath + ": " + e);
        }
    }
}
