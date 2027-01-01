#!/usr/bin/env python3
"""Generate the Flink SQL chart from a benchmark run.

Reads the ms/op TSV (default target/bench-throughput-FlinkSql.tsv) and fills
charts/templates/flink/flink_sql.svg.tmpl: per query, Flink's parquet format beside
hardwood-parquet, in one panel for local disk and one for S3, each with an axis of its own.
Below the S3 queries, what each format read from S3.

Versions and the emulated S3's settings come from the run's bench-meta-FlinkSql.tsv
sidecar; generation fails early if it is missing.

Usage:
    python charts/make-flink-chart.py [--results-dir DIR]   # default target/ -> target/charts/

Stdlib only; no third-party dependencies.
"""
import argparse
import math
import os
from pathlib import Path

from chartlib import (PLOT, Y0, cell, fmt, fmt_tick, geom, load, nice_step, render,
                      render_pngs, require_meta)

# query, and its two label lines
LOCAL = [
    ("full", "Taxi", "20 columns"),
    ("window", "Taxi", "one week"),
    ("location", "Taxi", "one zone"),
    ("q1", "TPC-H Q1", "aggregation"),
    ("q6", "TPC-H Q6", "three filters"),
    ("join", "TPC-H", "small join"),
    ("nested", "Places", "nested"),
    ("lookup", "Events", "one UUID"),
]
S3 = [("s3:" + query, title, detail) for query, title, detail in LOCAL
      if query in ("full", "window", "location", "lookup")]
PARQUET, HARDWOOD = "#f08c00", "#1971c2"
BAR_W, BAR_GAP = 29, 3


def panel(data, name, queries, left, right, fetched=None):
    """The gridlines, tick labels, baseline and bars of `queries` between `left` and `right`, and
    below them the texts `fetched` holds per query."""
    groups = [(title, detail, [cell(data, "{}[{}]".format(contender, query), "unpinned", name)["ms"]
                               for contender in ("parquet", "hardwood-parquet")])
              for query, title, detail in queries]
    top = max(max(bars) for _, _, bars in groups)
    step = nice_step(top)
    steps = math.ceil(top / step - 1e-9)
    scale = PLOT / (steps * step)
    svg = []
    for k in range(steps + 1):
        y = Y0 - k * step * scale
        svg.append('<line x1="{}" y1="{y:.1f}" x2="{}" y2="{y:.1f}" stroke="{}" stroke-width="{}"/>'.format(
            left, right, *(("#ececec", 1) if k else ("#bbb", 1.5)), y=y))
        svg.append('<text x="{}" y="{:.1f}" font-size="11" fill="#adb5bd" text-anchor="end">{}</text>'.format(
            left - 8, y + 4, fmt_tick(k * step)))
    pitch = (right - left) / len(groups)
    for i, (title, detail, bars) in enumerate(groups):
        centre = left + pitch * (i + 0.5)
        x = centre - BAR_W - BAR_GAP / 2
        for value, color in zip(bars, (PARQUET, HARDWOOD)):
            g = geom(value, scale)
            svg.append('<rect x="{:.1f}" y="{}" width="{}" height="{}" rx="2" fill="{}"/>'.format(
                x, g["y"], BAR_W, g["h"], color))
            svg.append('<text x="{:.1f}" y="{}" font-size="11" font-weight="700" fill="#495057" '
                       'text-anchor="middle">{}</text>'.format(x + BAR_W / 2, g["ly"], fmt(value)))
            x += BAR_W + BAR_GAP
        texts = [(420, 12.5, "#1a1a1a", title), (436, 11.5, "#868e96", detail),
                 (455, 12.5, "#1a1a1a", "{:.1f}×".format(bars[0] / bars[1]))]
        if fetched:
            texts.append((472, 11.5, "#868e96", fetched[queries[i][0]]))
        for y, size, fill, text in texts:
            svg.append('<text x="{:.1f}" y="{}" font-size="{}" font-weight="{}" fill="{}" '
                       'text-anchor="middle">{}</text>'.format(
                           centre, y, size, 400 if fill == "#868e96" else 700, fill, text))
    return "\n  ".join(svg)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--results-dir", default="target",
                    help="directory holding bench-throughput/-meta-FlinkSql.tsv (default target)")
    ap.add_argument("--results", default=None, help="override the ms/op TSV")
    ap.add_argument("--out", default=None, help="output directory (default <results-dir>/charts)")
    ap.add_argument("--machine", default=None,
                    help="override the hardware label (default: the `machine` key from the meta sidecar)")
    args = ap.parse_args()

    results = args.results or os.path.join(args.results_dir, "bench-throughput-FlinkSql.tsv")
    if not os.path.exists(results):
        raise SystemExit("no Flink results at {} — run run-flink.sh first".format(results))
    out = Path(args.out) if args.out else Path(args.results_dir) / "charts"
    out.mkdir(parents=True, exist_ok=True)

    meta = require_meta(results, ["flink", "java", "s3", "scaleFactor"])
    data = load(results)
    missing = [c for c in ("{}[{}]".format(contender, query) for query, _, _ in LOCAL + S3
                           for contender in ("parquet", "hardwood-parquet")) if c not in data]
    if missing:
        raise SystemExit("the chart needs every default workload through both formats; {} lacks {}".format(
            results, ", ".join(missing)))
    require_meta(results, ["bytes.{}[{}]".format(contender, query) for query, _, _ in S3
                           for contender in ("parquet", "hardwood-parquet")])
    fetched = {query: " / ".join("{:.0f}".format(int(meta["bytes.{}[{}]".format(contender, query)]) / 2**20)
                                 for contender in ("parquet", "hardwood-parquet")) + " MiB"
               for query, _, _ in S3}
    latency, bandwidth = map(int, meta["s3"].split())
    subst = {
        "local": panel(data, results, LOCAL, 70, 690),
        "s3": panel(data, results, S3, 770, 1080, fetched),
        "storage": "{} ms, {:.0f} MB/s per connection".format(latency, bandwidth / 1024),
        "flink": meta["flink"],
        "scale": meta["scaleFactor"],
        "java": meta["java"],
        "machine": args.machine or meta.get("machine") or "unknown machine",
    }
    render_pngs([render("flink/flink_sql.svg.tmpl", out / "flink_sql.svg", subst)])


if __name__ == "__main__":
    main()
