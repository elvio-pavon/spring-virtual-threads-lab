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


def measured_metric(summary, base):
    """Return the k6 submetric for the measure scenario.

    The whole-test rollup includes warmup, so a missing measure submetric is
    an error rather than a fallback.
    """
    metrics = {} if not summary else (summary.get("metrics") or {})
    chosen = None
    for name in metrics:
        if name == base or not name.startswith(base + "{"):
            continue
        if "scenario:measure" not in name:
            continue
        if "expected_response" in name:
            continue
        if chosen is None or name.count(",") < chosen.count(","):
            chosen = name
    if chosen is None:
        return None
    values = metric_values(summary, chosen)
    return values if values else None


def duration_seconds(value):
    if value is None:
        return None
    text = str(value).strip()
    if text.endswith("s") and text[:-1].isdigit():
        return int(text[:-1])
    if text.endswith("m") and text[:-1].isdigit():
        return int(text[:-1]) * 60
    if text.isdigit():
        return int(text)
    return None


def measure_throughput(reqs, metadata):
    count = pick(reqs or {}, "count")
    seconds = duration_seconds(metadata.get("duration"))
    if count is None or seconds is None or seconds <= 0:
        return None
    return float(count) / float(seconds)


def sample_rows(path):
    file = Path(path)
    if not file.is_file():
        return []
    rows = []
    with file.open(encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            rows.append(row)
    return rows


def check_measurement_window(rows, metadata):
    start = metadata.get("measureStartMs")
    end = metadata.get("measureEndMs")
    if start is None or end is None:
        return "metadata is missing measureStartMs or measureEndMs"
    start = int(start)
    end = int(end)
    late_slack_ms = 2000
    if not rows:
        return "metrics.csv has no samples"
    outside = []
    for row in rows:
        raw = (row.get("timestamp_ms") or "").strip()
        if not raw:
            continue
        stamp = int(raw)
        if stamp < start or stamp > end + late_slack_ms:
            outside.append(stamp)
    if outside:
        return (
            f"{len(outside)} sample(s) outside the k6 measure window "
            f"[{start}, {end}] (2s slack after k6 exit): {outside[:5]}"
        )
    return None


def acquire_delta(rows):
    points = []
    for row in rows:
        raw_sum = (row.get("hikari_acquire_seconds_sum") or "").strip()
        raw_count = (row.get("hikari_acquire_seconds_count") or "").strip()
        if not raw_sum or not raw_count:
            continue
        points.append((float(raw_sum), float(raw_count)))
    if len(points) < 2:
        return None
    delta_sum = points[-1][0] - points[0][0]
    delta_count = points[-1][1] - points[0][1]
    mean = (delta_sum / delta_count) if delta_count > 0 else None
    return delta_sum, delta_count, mean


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


def column_peak(rows, column):
    peak = None
    for row in rows:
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
    duration = measured_metric(summary, "http_req_duration")
    reqs = measured_metric(summary, "http_reqs")
    failed = measured_metric(summary, "http_req_failed")
    checks = measured_metric(summary, "checks")
    throughput = measure_throughput(reqs, metadata)

    missing = []
    if duration is None:
        missing.append("http_req_duration{scenario:measure}")
    if reqs is None:
        missing.append("http_reqs{scenario:measure}")
    if failed is None:
        missing.append("http_req_failed{scenario:measure}")
    if throughput is None and reqs is not None:
        missing.append("measure duration for throughput")
    metric_error = None
    if missing:
        metric_error = "missing measure-window metric(s): " + ", ".join(missing)

    rows = sample_rows(run / "metrics.csv")
    window_error = check_measurement_window(rows, metadata)
    pending_peak = column_peak(rows, "hikari_pending")
    active_peak = column_peak(rows, "hikari_active")
    threads_peak = column_peak(rows, "jvm_threads_live")
    acquire = acquire_delta(rows)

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
        f"- fanoutDemand: {field(metadata, 'fanoutDemand')}",
        f"- downstreamReadTimeout: {field(metadata, 'downstreamReadTimeout')}",
        f"- maxDelayMs: {field(metadata, 'maxDelayMs')}",
        f"- warmup: {field(metadata, 'warmup')}",
        f"- k6Status: {field(metadata, 'k6Status')}",
        "",
        "## Result",
        "",
        f"VUS={field(metadata, 'vus')} tomcatMaxThreads={field(metadata, 'tomcatMaxThreads')}",
        field(metadata, "saturationNote"),
        "",
        "## k6",
        "",
        "| metric | value |",
        "| --- | --- |",
        f"| p50 ms | {fmt(pick(duration or {}, 'p(50)', 'med'))} |",
        f"| p95 ms | {fmt(pick(duration or {}, 'p(95)'))} |",
        f"| p99 ms | {fmt(pick(duration or {}, 'p(99)'))} |",
        f"| avg ms | {fmt(pick(duration or {}, 'avg'))} |",
        f"| max ms | {fmt(pick(duration or {}, 'max'))} |",
        f"| requests | {fmt(pick(reqs or {}, 'count'), 0)} |",
        f"| throughput rps | {fmt(throughput)} |",
        f"| error rate | {fmt(pick(failed or {}, 'rate', 'value'), 4)} |",
        f"| checks rate | {fmt(pick(checks or {}, 'rate', 'value'), 4)} |",
        "",
        "Latency, request count, and error rate are the k6 `measure` scenario only "
        "(warmup iterations are excluded). "
        "Throughput is the measure-window request count divided by the configured "
        "measure duration. "
        "Error rate is `http_req_failed` for responses outside HTTP 200.",
        "",
        "## Hikari and JVM samples",
        "",
        f"- hikari pending peak: {fmt(pending_peak)}",
        f"- hikari active peak: {fmt(active_peak)}",
        f"- jvm_threads_live peak: {fmt(threads_peak)}",
        f"- hikari acquire mean over window (seconds): {fmt(None if acquire is None else acquire[2], 6)}",
        f"- hikari acquire delta count: {fmt(None if acquire is None else acquire[1], 0)}",
        f"- hikari acquire delta sum seconds: {fmt(None if acquire is None else acquire[0], 6)}",
        "",
        "`jvm_threads_live` counts platform threads. It does not count virtual threads.",
        "Acquire time is the change in `hikari_acquire_seconds_sum` / `hikari_acquire_seconds_count` "
        "between the first and last scrape of the measure window, not the process-lifetime counters.",
        "",
        "Raw files: `k6-summary.json`, `metrics.csv`, `prometheus-last.txt`, `service.log`, `downstream.log`.",
        "",
    ]
    if metric_error:
        lines.append(f"Measure-window metric check failed: {metric_error}")
        lines.append("")
    if window_error:
        lines.append(f"Measurement window check failed: {window_error}")
        lines.append("")
    (run / "summary.md").write_text("\n".join(line for line in lines if line is not None), encoding="utf-8")
    if metric_error:
        print(metric_error, file=sys.stderr)
        return 1
    if window_error:
        print(window_error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
