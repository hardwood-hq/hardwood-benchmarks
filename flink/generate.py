"""Generates the tables of run-flink.sh that are not downloaded:

    generate.py lineitem|supplier SCALE_FACTOR OUT_DIR
    generate.py events ROWS OUT_DIR

Each table is FILES files, one per reader at the script's parallelism: Flink makes one split of a
local file. lineitem and supplier are TPC-H's, from DuckDB's dbgen, in row groups of a million rows,
their files ranges of the key. The trace_id of events is a random UUID with a Bloom filter per row
group, so neither min/max statistics nor a dictionary can rule a row group out. events.trace_id holds
the trace_id of one row.
"""
import os
import sys

import numpy as np

ROW_GROUP = 500_000
FILES = 4


def tpch(table, key, scale_factor, out):
    import duckdb

    con = duckdb.connect()
    con.execute("INSTALL tpch; LOAD tpch")
    con.execute(f"CALL dbgen(sf={float(scale_factor)})")
    os.makedirs(f"{out}/{table}", exist_ok=True)
    last = con.execute(f"SELECT MAX({key}) FROM {table}").fetchone()[0]
    for i in range(FILES):
        con.execute(f"COPY (SELECT * FROM {table} WHERE {key} > {last * i // FILES} AND {key} <= {last * (i + 1) // FILES}) "
                    f"TO '{out}/{table}/{table}-{i}.parquet' (FORMAT parquet, COMPRESSION snappy, ROW_GROUP_SIZE 1000000)")


def uuids(rng, n):
    """n random UUIDs (version 4) as an Arrow string array."""
    import pyarrow as pa

    raw = rng.integers(0, 256, size=(n, 16), dtype=np.uint8)
    raw[:, 6] = (raw[:, 6] & 0x0F) | 0x40
    raw[:, 8] = (raw[:, 8] & 0x3F) | 0x80
    digits = np.frombuffer(b"0123456789abcdef", dtype=np.uint8)
    text = np.full((n, 36), ord("-"), dtype=np.uint8)
    hex_digits = np.empty((n, 32), dtype=np.uint8)
    hex_digits[:, 0::2] = digits[raw >> 4]
    hex_digits[:, 1::2] = digits[raw & 15]
    text[:, [i for i in range(36) if i not in (8, 13, 18, 23)]] = hex_digits
    offsets = np.arange(0, 36 * (n + 1), 36, dtype=np.int32)
    return pa.StringArray.from_buffers(n, pa.py_buffer(offsets), pa.py_buffer(text.tobytes()))


def events(rows, out):
    import pyarrow as pa
    import pyarrow.parquet as pq

    rows = int(rows)
    rng = np.random.default_rng(2237)
    schema = pa.schema([("trace_id", pa.string()), ("event_time", pa.timestamp("us")), ("user_id", pa.int64()),
                        ("status", pa.int32()), ("duration_ms", pa.float64()), ("service", pa.string())])
    services = pa.array([f"service-{i:02d}" for i in range(40)])
    os.makedirs(f"{out}/events", exist_ok=True)
    writers = [pq.ParquetWriter(f"{out}/events/events-{i}.parquet", schema, compression="snappy", write_page_index=True,
                                bloom_filter_options={"trace_id": {"ndv": ROW_GROUP, "fpp": 0.01}}) for i in range(FILES)]
    present = None
    for start in range(0, rows, ROW_GROUP):
        n = min(ROW_GROUP, rows - start)
        ids = uuids(rng, n)
        times = 1_767_225_600_000_000 + (np.arange(start, start + n, dtype=np.int64) * 1_000) + rng.integers(0, 1_000, n)
        table = pa.Table.from_arrays([
            ids, pa.array(times, pa.timestamp("us")), pa.array(rng.integers(0, 1_000_000, n)),
            pa.array(rng.choice([200, 200, 200, 404, 500], n).astype(np.int32)),
            pa.array(np.round(rng.gamma(2.0, 40.0, n), 3)), services.take(pa.array(rng.integers(0, 40, n)))], schema=schema)
        if present is None and start + n > rows * 3 // 5:
            present = ids[n // 2].as_py()
        writers[start * FILES // rows].write_table(table, row_group_size=ROW_GROUP)
    for writer in writers:
        writer.close()
    with open(f"{out}/events.trace_id", "w") as f:
        f.write(present)


if __name__ == "__main__":
    name, parameter, directory = sys.argv[1:]
    if name == "events":
        events(parameter, directory)
    else:
        tpch(name, {"lineitem": "l_orderkey", "supplier": "s_suppkey"}[name], parameter, directory)
