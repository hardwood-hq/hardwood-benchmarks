/*
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Copyright The original authors
 *
 *  Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.hardwood.benchmarks.flink;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.flink.api.common.RuntimeExecutionMode;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.ExecutionOptions;
import org.apache.flink.configuration.MemorySize;
import org.apache.flink.configuration.TaskManagerOptions;
import org.apache.flink.core.fs.FileSystem;
import org.apache.flink.core.plugin.DefaultPluginManager;
import org.apache.flink.core.plugin.DirectoryBasedPluginFinder;
import org.apache.flink.core.plugin.PluginConfig;
import org.apache.flink.runtime.minicluster.MiniCluster;
import org.apache.flink.runtime.minicluster.MiniClusterConfiguration;
import org.apache.flink.streaming.util.TestStreamEnvironment;
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.table.api.config.ExecutionConfigOptions;
import org.apache.flink.types.Row;
import org.apache.flink.util.CloseableIterator;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/// Flink SQL over NYC Yellow Taxi files on a MiniCluster, read through Flink's `parquet` format
/// and through Hardwood's `hardwood-parquet`. Each invocation runs one batch job to completion.
///
/// - `full`: every one of the 2025 schema's 20 columns, each folded into an aggregate that
///   reads its values (`SUM`, `MAX` of a timestamp, `SUM(CHAR_LENGTH(...))` of a string), as
///   Flink's columnar rows are lazy and a sink that ignores a field would skip decoding it.
/// - `narrow`: three numeric columns.
/// - `window`, `location`, `positive`: `narrow` under a filter, which `hardwood-parquet` skips
///   by and `parquet` does not: one week of pickup times (row groups of other weeks skipped),
///   pickups at JFK (no row group skipped, about 5 % of the rows), positive fares (most rows).
///   The forked JVM runs in UTC, in which `hardwood-parquet` pushes timestamp filters.
///
/// `storage` says where the files are read from:
///
/// - `local`: a copy in `java.io.tmpdir`, as reads from a bind mount time the mount.
/// - `s3`: the bucket of the s3-env.sh endpoint (`perf.s3.dataDir`), through Flink's native S3
///   file system, from S3Proxy directly (`perf.s3.directEndpoint`): the native file system
///   requests every range up to the end of the file and aborts it, and Toxiproxy keeps reading
///   the rest of each aborted response into memory until it is killed.
/// - `s3a`: the same bucket through `flink-s3-fs-hadoop` (S3A) with the `random` input policy,
///   which requests each range exactly, through Toxiproxy's latency and bandwidth
///   (`perf.s3.shapedEndpoint`). Its Hadoop 3.3 needs Java 23 or earlier.
///
/// Both S3 file systems are loaded as plugins from `flink/target/s3-plugins`.
/// Before timing, the trial runs its query through both formats and fails unless they agree.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3)
@Measurement(iterations = 5)
@Fork(value = 1, jvmArgs = { "-Xmx6g", "-Duser.timezone=UTC", "--enable-native-access=ALL-UNNAMED", "--add-modules", "jdk.incubator.vector",
        "--add-opens=java.base/java.util=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED" })
public class FlinkScanBenchmark {

    private static final Map<String, String> QUERIES = Map.of(
            "full", """
                    SELECT SUM(VendorID), MAX(tpep_pickup_datetime), MAX(tpep_dropoff_datetime), SUM(passenger_count),
                      SUM(trip_distance), SUM(RatecodeID), SUM(CHAR_LENGTH(store_and_fwd_flag)), SUM(PULocationID),
                      SUM(DOLocationID), SUM(payment_type), SUM(fare_amount), SUM(extra), SUM(mta_tax), SUM(tip_amount),
                      SUM(tolls_amount), SUM(improvement_surcharge), SUM(total_amount), SUM(congestion_surcharge),
                      SUM(Airport_fee), SUM(cbd_congestion_fee)
                    FROM %s""",
            "narrow", "SELECT SUM(passenger_count), SUM(trip_distance), SUM(fare_amount) FROM %s",
            "window", """
                    SELECT SUM(passenger_count), SUM(trip_distance), SUM(fare_amount) FROM %s
                    WHERE tpep_pickup_datetime >= TIMESTAMP '2025-01-25 00:00:00'
                      AND tpep_pickup_datetime < TIMESTAMP '2025-02-01 00:00:00'""",
            "location", "SELECT SUM(passenger_count), SUM(trip_distance), SUM(fare_amount) FROM %s WHERE PULocationID = 132",
            "positive", "SELECT SUM(passenger_count), SUM(trip_distance), SUM(fare_amount) FROM %s WHERE fare_amount > 0");

    private static final String BUCKET = "test-bucket";
    private static final String PREFIX = "flink-scan";

    private static final String COLUMNS = """
            VendorID INT, tpep_pickup_datetime TIMESTAMP(6), tpep_dropoff_datetime TIMESTAMP(6),
            passenger_count BIGINT, trip_distance DOUBLE, RatecodeID BIGINT, store_and_fwd_flag STRING,
            PULocationID INT, DOLocationID INT, payment_type BIGINT, fare_amount DOUBLE, extra DOUBLE,
            mta_tax DOUBLE, tip_amount DOUBLE, tolls_amount DOUBLE, improvement_surcharge DOUBLE,
            total_amount DOUBLE, congestion_surcharge DOUBLE, Airport_fee DOUBLE, cbd_congestion_fee DOUBLE""";

    @Param({ "parquet", "hardwood-parquet" })
    public String format;

    @Param({ "full", "narrow", "window", "location", "positive" })
    public String query;

    @Param({ "1" })
    public int parallelism;

    @Param({ "local" })
    public String storage;

    private MiniCluster cluster;
    private StreamTableEnvironment tables;
    private String sql;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        Configuration config = new Configuration();
        String location;
        if (storage.equals("s3") || storage.equals("s3a")) {
            copyData(Path.of(System.getProperty("perf.s3.dataDir"), BUCKET, PREFIX));
            config.setString("s3.path.style.access", "true");
            config.setString("s3.access-key", "access");
            config.setString("s3.secret-key", "secret");
            String plugin;
            if (storage.equals("s3")) {
                plugin = "native";
                config.setString("s3.endpoint", System.getProperty("perf.s3.directEndpoint"));
                config.setString("s3.region", "us-east-1");
                // S3Proxy answers the checksum mode header of a validated GET with 501
                config.setString("s3.checksum-validation.enabled", "false");
            }
            else {
                plugin = "hadoop";
                config.setString("s3.endpoint", System.getProperty("perf.s3.shapedEndpoint"));
                config.setString("s3.endpoint.region", "us-east-1");
                config.setString("s3.experimental.input.fadvise", "random");
                // S3Proxy's filesystem backend returns no ETag on ranged GETs
                config.setString("s3.change.detection.mode", "none");
                config.setString("s3.change.detection.version.required", "false");
            }
            FileSystem.initialize(config, new DefaultPluginManager(
                    new DirectoryBasedPluginFinder(Path.of("flink/target/s3-plugins", plugin)).findPlugins(),
                    PluginConfig.fromConfiguration(config).getAlwaysParentFirstPatterns()));
            location = storage + "://" + BUCKET + "/" + PREFIX + "/";
        }
        else if (storage.equals("local")) {
            location = copyData(Path.of(System.getProperty("java.io.tmpdir"), "flink-scan-benchmark")).toUri().toString();
        }
        else {
            throw new IllegalArgumentException("Unknown storage " + storage);
        }
        config.set(TaskManagerOptions.MANAGED_MEMORY_SIZE, MemorySize.parse("512m"));
        cluster = new MiniCluster(new MiniClusterConfiguration.Builder()
                .setConfiguration(config)
                .setNumTaskManagers(1)
                .setNumSlotsPerTaskManager(parallelism)
                .build());
        cluster.start();
        Configuration envConfig = new Configuration();
        envConfig.set(ExecutionOptions.RUNTIME_MODE, RuntimeExecutionMode.BATCH);
        TestStreamEnvironment env = new TestStreamEnvironment(cluster, envConfig, parallelism, List.of(), List.of());
        tables = StreamTableEnvironment.create(env, EnvironmentSettings.inBatchMode());
        tables.getConfig().set(ExecutionConfigOptions.TABLE_EXEC_RESOURCE_DEFAULT_PARALLELISM, parallelism);
        for (String f : List.of("parquet", "hardwood-parquet")) {
            tables.executeSql("CREATE TABLE `" + f + "` (" + COLUMNS + ") WITH ('connector' = 'filesystem', 'path' = '"
                    + location + "', 'format' = '" + f + "')");
        }
        sql = QUERIES.get(query).formatted("`" + format + "`");
        gate();
    }

    /// Fails unless both formats produce the same result for the trial's query: exactly, but
    /// for `DOUBLE` sums, whose last digits follow the order splits are read in, which varies
    /// from job to job over several files.
    private void gate() throws Exception {
        List<Row> expected = run(QUERIES.get(query).formatted("`parquet`"));
        List<Row> actual = run(QUERIES.get(query).formatted("`hardwood-parquet`"));
        if (!agree(expected.get(0), actual.get(0))) {
            throw new IllegalStateException("Formats disagree on " + query + ": parquet " + expected + ", hardwood-parquet " + actual);
        }
        System.out.println("Gate passed for " + query + ": " + actual);
    }

    private static boolean agree(Row expected, Row actual) {
        for (int i = 0; i < expected.getArity(); i++) {
            Object e = expected.getField(i);
            Object a = actual.getField(i);
            boolean same = e instanceof Double ed && a instanceof Double ad
                    ? Math.abs(ed - ad) <= 1e-9 * Math.abs(ed)
                    : e.equals(a);
            if (!same) {
                return false;
            }
        }
        return expected.getArity() == actual.getArity();
    }

    private static Path copyData(Path target) throws IOException {
        Path source = Path.of(System.getProperty("data.dir", "../target/tlc-trip-record-data"));
        List<String> months = List.of(System.getProperty("perf.months", "2025-01").split(","));
        Files.createDirectories(target);
        try (Stream<Path> stale = Files.list(target)) {
            for (Path file : stale.toList()) {
                if (!months.contains(file.getFileName().toString().replace("yellow_tripdata_", "").replace(".parquet", ""))) {
                    Files.delete(file);
                }
            }
        }
        for (String month : months) {
            String name = "yellow_tripdata_" + month + ".parquet";
            Path copy = target.resolve(name);
            if (!Files.exists(copy) || Files.size(copy) != Files.size(source.resolve(name))) {
                Files.copy(source.resolve(name), copy, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return target;
    }

    private List<Row> run(String statement) throws Exception {
        List<Row> rows = new ArrayList<>();
        try (CloseableIterator<Row> it = tables.executeSql(statement).collect()) {
            it.forEachRemaining(rows::add);
        }
        return rows;
    }

    @Benchmark
    public List<Row> scan() throws Exception {
        return run(sql);
    }

    @TearDown(Level.Trial)
    public void tearDown() throws Exception {
        cluster.close();
    }
}
