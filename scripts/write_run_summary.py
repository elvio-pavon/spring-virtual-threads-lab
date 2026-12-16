#!/usr/bin/env python3
"""Turn a k6 summary export and the metrics csv into summary.md."""

import csv
import json
import sys
from pathlib import Path


def load_json(path):
    file = Path(path)
    if not file.is_file():
        return None
    return json.loads(file.read_text(encoding="utf-8"))


def metric_values(summary, name):
    if not summary:
        return {}
    metric = (summary.get("metrics") or {}).get(name) or {}
    if isinstance(metric.get("values"), dict):
        metric = metric["values"]
    return metric if isinstance(metric, dict) else {}


def field(metadata, key):
    value = metadata.get(key)
    return "" if value is None else value


def pick(values, *keys):
    for key in keys:
        if key in values and values[key] is not None:
            return values[key]
    return None


def fmt(value, digits=2):
    if value is None:
        return "not in summary"
    if isinstance(value, float):
        return f"{value:.{digits}f}"
    return str(value)


def column_peak(path, column):
    file = Path(path)
    if not file.is_file():
        return None
    peak = None
    with file.open(encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            raw = (row.get(column) or "").strip()
            if not raw:
                continue
            try:
                value = float(raw)
            except ValueError:
                continue
            peak = value if peak is None else max(peak, value)
    return peak


def main():
    if len(sys.argv) != 2:
        print("usage: write_run_summary.py <run-directory>", file=sys.stderr)
        return 2
    run = Path(sys.argv[1])
    metadata = load_json(run / "metadata.json") or {}
    summary = load_json(run / "k6-summary.json")
    duration = metric_values(summary, "http_req_duration")
    reqs = metric_values(summary, "http_reqs")
    failed = metric_values(summary, "http_req_failed")
    checks = metric_values(summary, "checks")

    pending_peak = column_peak(run / "metrics.csv", "hikari_pending")
    active_peak = column_peak(run / "metrics.csv", "hikari_active")
    threads_peak = column_peak(run / "metrics.csv", "jvm_threads_live")

    lines = [
        f"# {metadata.get('mode', '?')} / {metadata.get('scenario', '?')}",
        "",
        "Measured by this run. Not a baseline.",
        "",
        "## Configuration",
        "",
        f"- mode: {field(metadata, 'mode')}",
        f"- scenario: {field(metadata, 'scenario')}",
        f"- profile: {field(metadata, 'profile')}",
        f"- vus: {field(metadata, 'vus')}",
        f"- duration: {field(metadata, 'duration')}",
        f"- delayMs: {field(metadata, 'delayMs')}",
        f"- fanoutN: {field(metadata, 'fanoutN')}",
        f"- strategy: {field(metadata, 'strategy')}",
        f"- hikariMaxPoolSize: {field(metadata, 'hikariMaxPoolSize')}",
        f"- hikariConnectionTimeoutMs: {field(metadata, 'hikariConnectionTimeoutMs')}",
        f"- tomcatMaxThreads: {field(metadata, 'tomcatMaxThreads')}",
        f"- fanoutPlatformPoolSize: {field(metadata, 'fanoutPlatformPoolSize')}",
        f"- pinningMode: {field(metadata, 'pinningMode')}",
        f"- stubMaxConcurrent: {field(metadata, 'stubMaxConcurrent')}",
        f"- stubTomcatMaxThreads: {field(metadata, 'stubTomcatMaxThreads')}",
        f"- stubVirtualThreads: {field(metadata, 'stubVirtualThreads')}",
        f"- k6Status: {field(metadata, 'k6Status')}",
        "",
        "## k6",
        "",
        "| metric | value |",
        "| --- | --- |",
        f"| p50 ms | {fmt(pick(duration, 'p(50)', 'med'))} |",
        f"| p95 ms | {fmt(pick(duration, 'p(95)'))} |",
        f"| p99 ms | {fmt(pick(duration, 'p(99)'))} |",
        f"| avg ms | {fmt(pick(duration, 'avg'))} |",
        f"| max ms | {fmt(pick(duration, 'max'))} |",
        f"| requests | {fmt(pick(reqs, 'count'), 0)} |",
        f"| throughput rps | {fmt(pick(reqs, 'rate'))} |",
        f"| error rate | {fmt(pick(failed, 'rate', 'value'), 4)} |",
        f"| checks rate | {fmt(pick(checks, 'rate', 'value'), 4)} |",
        "",
        "Latency columns are `http_req_duration` in milliseconds. "
        "Error rate is k6 `http_req_failed` (responses outside HTTP 200, because the scripts set that expectation).",
        "",
        "## Hikari and JVM samples",
        "",
        f"- hikari pending peak: {fmt(pending_peak)}",
        f"- hikari active peak: {fmt(active_peak)}",
        f"- jvm_threads_live peak: {fmt(threads_peak)}",
        "",
        "`jvm_threads_live` counts platform threads. It does not count virtual threads.",
        "Acquire time is the Prometheus counter pair in `metrics.csv` "
        "(`hikari_acquire_seconds_sum` / `hikari_acquire_seconds_count`), which includes acquires from before the load started.",
        "",
        "Raw files: `k6-summary.json`, `metrics.csv`, `prometheus-last.txt`, `service.log`, `downstream.log`.",
        "",
    ]
    (run / "summary.md").write_text("\n".join(lines), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
