#!/usr/bin/env python3
"""Unit tests for measure-window summary writing."""

import json
import sys
import tempfile
import unittest
from pathlib import Path

import write_run_summary as writer


def write_run(directory, summary, duration="30s"):
    run = Path(directory)
    (run / "metadata.json").write_text(
        json.dumps(
            {
                "mode": "virtual",
                "scenario": "db",
                "duration": duration,
                "measureStartMs": 1000,
                "measureEndMs": 31000,
            }
        ),
        encoding="utf-8",
    )
    (run / "k6-summary.json").write_text(json.dumps(summary), encoding="utf-8")
    (run / "metrics.csv").write_text(
        "timestamp_ms,hikari_active,hikari_idle,hikari_pending,"
        "hikari_acquire_seconds_sum,hikari_acquire_seconds_count,jvm_threads_live\n"
        "1000,10,0,10,0.0,0,25\n"
        "31000,10,0,8,3.0,10,25\n",
        encoding="utf-8",
    )
    return run


def run_writer(run):
    old = sys.argv
    try:
        sys.argv = ["write_run_summary.py", str(run)]
        return writer.main()
    finally:
        sys.argv = old


class WriteRunSummaryTest(unittest.TestCase):
    def test_uses_measure_window_and_divides_by_duration(self):
        summary = {
            "metrics": {
                "http_req_duration": {"p(50)": 900, "p(95)": 900, "p(99)": 900, "avg": 900, "max": 900},
                "http_req_duration{scenario:measure}": {
                    "p(50)": 400,
                    "p(95)": 410,
                    "p(99)": 420,
                    "avg": 405,
                    "max": 500,
                },
                "http_reqs": {"count": 2000, "rate": 50.0},
                "http_reqs{scenario:measure}": {"count": 1488, "rate": 37.2},
                "http_req_failed": {"value": 0},
                "http_req_failed{scenario:measure}": {"value": 0},
                "checks": {"value": 1},
                "checks{scenario:measure}": {"value": 1},
            }
        }
        with tempfile.TemporaryDirectory() as tmp:
            run = write_run(tmp, summary)
            status = run_writer(run)
            text = (run / "summary.md").read_text(encoding="utf-8")
        self.assertEqual(status, 0)
        self.assertIn("| p50 ms | 400 |", text)
        self.assertIn("| p99 ms | 420 |", text)
        self.assertIn("| requests | 1488 |", text)
        self.assertIn("| throughput rps | 49.60 |", text)
        self.assertNotIn("| throughput rps | 37.20 |", text)
        self.assertNotIn("| requests | 2000 |", text)

    def test_missing_measure_metric_fails_instead_of_falling_back(self):
        summary = {
            "metrics": {
                "http_req_duration": {"p(50)": 900, "p(95)": 900, "p(99)": 900, "avg": 900, "max": 900},
                "http_reqs": {"count": 2000, "rate": 50.0},
                "http_req_failed": {"value": 0},
                "http_req_failed{scenario:measure}": {"value": 0},
                "checks": {"value": 1},
            }
        }
        with tempfile.TemporaryDirectory() as tmp:
            run = write_run(tmp, summary)
            status = run_writer(run)
            text = (run / "summary.md").read_text(encoding="utf-8")
        self.assertEqual(status, 1)
        self.assertIn("missing measure-window metric(s)", text)
        self.assertIn("http_req_duration{scenario:measure}", text)
        self.assertIn("http_reqs{scenario:measure}", text)
        self.assertNotIn("| p50 ms | 900 |", text)
        self.assertNotIn("| requests | 2000 |", text)


if __name__ == "__main__":
    unittest.main()
