#!/usr/bin/env python3
"""Scrape Prometheus text and append Hikari and JVM thread samples."""

import argparse
import sys
import time
import urllib.error
import urllib.request


COLUMNS = (
    "timestamp_ms",
    "hikari_active",
    "hikari_idle",
    "hikari_pending",
    "hikari_acquire_seconds_sum",
    "hikari_acquire_seconds_count",
    "jvm_threads_live",
)

METRICS = {
    "hikari_active": "hikaricp_connections_active",
    "hikari_idle": "hikaricp_connections_idle",
    "hikari_pending": "hikaricp_connections_pending",
    "hikari_acquire_seconds_sum": "hikaricp_connections_acquire_seconds_sum",
    "hikari_acquire_seconds_count": "hikaricp_connections_acquire_seconds_count",
    "jvm_threads_live": "jvm_threads_live_threads",
}


def sample(text, name):
    prefix_labeled = name + "{"
    prefix_plain = name + " "
    total = 0.0
    found = False
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        if line.startswith(prefix_labeled) or line.startswith(prefix_plain):
            raw = line[line.rfind(" ") + 1 :]
            try:
                total += float(raw)
                found = True
            except ValueError:
                continue
    return total if found else None


def scrape(url):
    with urllib.request.urlopen(url, timeout=2) as response:
        return response.read().decode("utf-8", errors="replace")


def cell(value):
    return "" if value is None else format_number(value)


def format_number(value):
    return f"{value:.6g}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--duration-seconds", type=float, required=True)
    parser.add_argument("--interval-seconds", type=float, default=1.0)
    args = parser.parse_args()

    deadline = time.monotonic() + args.duration_seconds
    with open(args.output, "w", encoding="utf-8") as handle:
        handle.write(",".join(COLUMNS) + "\n")
        handle.flush()
        while True:
            now = time.time()
            try:
                body = scrape(args.url)
                values = [sample(body, METRICS[column]) for column in COLUMNS[1:]]
            except (urllib.error.URLError, TimeoutError, OSError) as ex:
                print(f"scrape failed: {ex}", file=sys.stderr)
                values = [None] * (len(COLUMNS) - 1)
            handle.write(",".join([str(int(now * 1000)), *[cell(value) for value in values]]) + "\n")
            handle.flush()
            if time.monotonic() >= deadline:
                break
            time.sleep(args.interval_seconds)


if __name__ == "__main__":
    main()
