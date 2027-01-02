"""Samples what a Flink job costs besides its time, until it is terminated:

    sample.py OUT.csv TASKMANAGER_PIDS [TOXIPROXY_PID]

Every 50 ms, a line: the time in ms since the epoch, the CPU time in ms the TaskManagers have used so
far, and the bytes Toxiproxy has written so far, which are the S3 responses' (and the requests',
which are small beside them). report.py takes the differences over each job.
"""
import os
import sys
import time

TICK_MS = 1000 / os.sysconf("SC_CLK_TCK")


def cpu_ms(pid):
    with open(f"/proc/{pid}/stat") as f:
        fields = f.read().rpartition(")")[2].split()
    return (int(fields[11]) + int(fields[12])) * TICK_MS


def written(pid):
    with open(f"/proc/{pid}/io") as f:
        return int(dict(line.split(": ") for line in f.read().splitlines())["wchar"])


out, taskmanagers = sys.argv[1], sys.argv[2].split(",")
toxiproxy = sys.argv[3] if len(sys.argv) > 3 else None
with open(out, "w", buffering=1) as f:
    while True:
        f.write(f"{time.time() * 1000:.0f},{sum(map(cpu_ms, taskmanagers)):.0f},{written(toxiproxy) if toxiproxy else 0}\n")
        time.sleep(0.05)
