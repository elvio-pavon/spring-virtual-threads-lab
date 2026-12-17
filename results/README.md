# Results

`./scripts/run-experiment.sh` writes one directory per run:

```text
results/<utc-timestamp>-<mode>-<scenario>/
  metadata.json
  summary.md
  k6-summary.json
  k6.log
  metrics.csv
  prometheus-last.txt
  service.log
  downstream.log
  pinning.jfr          only when the run was started with JFR=1
```

Those files are gitignored. Commit nothing measured. Copy the numbers you want into `template.md` (locally) or into the Findings section of the repository README.

`metrics.csv` is a scrape of `/actuator/prometheus` about once a second during the k6 measure scenario (after warmup, until k6 exits). Columns:

- `hikari_active`, `hikari_idle`, `hikari_pending`
- `hikari_acquire_seconds_sum`, `hikari_acquire_seconds_count` (process-lifetime counters; `summary.md` reports the delta across this file)
- `jvm_threads_live` (platform threads, including carriers; virtual threads are not in this number)

`summary.md` repeats the k6 latency, throughput, and error rate next to the peak Hikari gauges from the csv.
