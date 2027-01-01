#!/usr/bin/env python3
"""Generate the Iceberg table scan chart from a benchmark run.

Reads the ms/op TSV (default target/bench-throughput-IcebergScanBenchmark.tsv) and fills
charts/templates/iceberg/iceberg_scans.svg.tmpl: per scan, IcebergGenerics beside
HardwoodGenerics, and for the scans with deletes Hardwood's time over a file that
holds the same rows without the deleted ones.

Row counts, sizes and versions come from the run's bench-meta-IcebergScanBenchmark.tsv
sidecar; generation fails early if it is missing.

Usage:
    python charts/make-iceberg-chart.py [--results-dir DIR]   # default target/ -> target/charts/

Stdlib only; no third-party dependencies.
"""
import argparse
import math
import os
from pathlib import Path

from chartlib import (PLOT, Y0, cell, fmt, fmt_tick, geom, load, nice_step, render,
                      render_pngs, require_meta, size_label)

# scan, its two label lines, and the scan of the same rows without deletes
GROUPS = [
    ("TAXI", "Taxi trips", "all rows", None),
    ("TAXI_FILTER", "Taxi, filtered", "0.2 % of the rows", None),
    ("LINEITEM", "TPC-H lineitem", "all rows", None),
    ("DELETION_VECTOR", "Taxi, deletes", "every 20th row", "REWRITTEN"),
    ("DELETION_VECTOR_RUNS", "Taxi, deletes", "half, in long runs", "REWRITTEN_RUNS"),
]
ICEBERG, HARDWOOD, REWRITTEN = "#f08c00", "#1971c2", "#a5d8ff"
BAR_W, BAR_GAP = 32, 4
PLOT_L, PLOT_R = 70, 740


def axis(top):
    """px per ms, and the gridline and tick label SVG up to the first step at or above `top`."""
    step = nice_step(top)
    steps = math.ceil(top / step - 1e-9)
    scale = PLOT / (steps * step)
    grid, labels = [], ['<text x="62" y="404">0</text>']
    for k in range(1, steps + 1):
        y = Y0 - k * step * scale
        grid.append('<line x1="{0}" y1="{2:.1f}" x2="{1}" y2="{2:.1f}"/>'.format(PLOT_L, PLOT_R, y))
        labels.append('<text x="62" y="{:.1f}">{}</text>'.format(y + 4, fmt_tick(k * step)))
    return scale, "\n    ".join(grid), "\n    ".join(labels)


def chart(data, name):
    def ms(contender, scan):
        return cell(data, "{}[{}]".format(contender, scan), "unpinned", name)["ms"]

    groups = []
    for scan, title, detail, rewritten in GROUPS:
        bars = [(ms("icebergGenerics", scan), ICEBERG), (ms("hardwoodGenerics", scan), HARDWOOD)]
        if rewritten:
            bars.append((ms("hardwoodGenerics", rewritten), REWRITTEN))
        groups.append((title, detail, bars))
    scale, grid, labels = axis(max(value for _, _, bars in groups for value, _ in bars))
    pitch = (PLOT_R - PLOT_L) / len(groups)
    svg = []
    for i, (title, detail, bars) in enumerate(groups):
        centre = PLOT_L + pitch * (i + 0.5)
        x = centre - (len(bars) * (BAR_W + BAR_GAP) - BAR_GAP) / 2
        for value, color in bars:
            g = geom(value, scale)
            svg.append('<rect x="{:.1f}" y="{}" width="{}" height="{}" rx="2" fill="{}"/>'.format(
                x, g["y"], BAR_W, g["h"], color))
            svg.append('<text x="{:.1f}" y="{}" font-size="11" font-weight="700" fill="#495057" '
                       'text-anchor="middle">{}</text>'.format(x + BAR_W / 2, g["ly"], fmt(value)))
            x += BAR_W + BAR_GAP
        for y, size, fill, text in ((420, 12.5, "#1a1a1a", title), (436, 11.5, "#868e96", detail),
                                    (455, 12.5, "#1a1a1a", "{:.1f}×".format(bars[0][0] / bars[1][0]))):
            svg.append('<text x="{:.1f}" y="{}" font-size="{}" font-weight="{}" fill="{}" '
                       'text-anchor="middle">{}</text>'.format(
                           centre, y, size, 400 if fill == "#868e96" else 700, fill, text))
    return {"gridlines": grid, "ticklabels": labels, "bars": "\n  ".join(svg)}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--results-dir", default="target",
                    help="directory holding bench-throughput/-meta-IcebergScanBenchmark.tsv (default target)")
    ap.add_argument("--results", default=None, help="override the ms/op TSV")
    ap.add_argument("--out", default=None, help="output directory (default <results-dir>/charts)")
    ap.add_argument("--machine", default=None,
                    help="override the hardware label (default: the `machine` key from the meta sidecar)")
    args = ap.parse_args()

    results = args.results or os.path.join(args.results_dir, "bench-throughput-IcebergScanBenchmark.tsv")
    if not os.path.exists(results):
        raise SystemExit("no Iceberg results at {} — run run-iceberg.sh first".format(results))
    out = Path(args.out) if args.out else Path(args.results_dir) / "charts"
    out.mkdir(parents=True, exist_ok=True)

    meta = require_meta(results, ["rows", "bytes", "lineitemRows", "lineitemBytes", "iceberg", "java"])
    subst = chart(load(results), results)
    subst["ds"] = "taxi {:.1f}M rows, {} · lineitem {:.1f}M rows, {}".format(
        float(meta["rows"]) / 1e6, size_label(float(meta["bytes"])),
        float(meta["lineitemRows"]) / 1e6, size_label(float(meta["lineitemBytes"])))
    subst["iceberg"] = meta["iceberg"]
    subst["java"] = meta["java"]
    subst["machine"] = args.machine or meta.get("machine") or "unknown machine"
    render_pngs([render("iceberg/iceberg_scans.svg.tmpl", out / "iceberg_scans.svg", subst)])


if __name__ == "__main__":
    main()
