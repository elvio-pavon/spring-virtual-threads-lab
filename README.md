# spring-virtual-threads-lab

Do virtual threads help an I/O-bound Spring Boot service, and when they do not, where does the bottleneck move?

The service spends its time waiting: on Postgres (`pg_sleep` while holding a pooled connection), on a slow HTTP stub, or on many of those HTTP calls at once. Two configurations serve the same endpoints. One turns on `spring.threads.virtual.enabled=true`. The other keeps Tomcat's platform thread pool and a fixed executor for fan-out. A k6 script records latency, throughput, and errors, and a second script samples Hikari and JVM thread metrics while the run is in progress.

The Findings section at the bottom records one set of runs from 2026-12-30 on a shared cloud VM. `results/` still has a blank template and a place for your own runs. Those Findings numbers are not a baseline for other machines.

## Stack

- JDK 25 (current LTS). Structured concurrency is still a preview API on this release (JEP 505). The service module is compiled with `--enable-preview`. The downstream stub is not.
- Spring Boot 4.2.0.
- Maven Wrapper, Flyway, HikariCP, Postgres 16 (Docker Compose for experiments, Testcontainers for tests).
- Micrometer Prometheus via Actuator.
- k6 2.4.0 for the load scripts. WireMock is used only inside the service's integration tests. The runnable downstream is a second small Spring Boot app.

Spring Boot's virtual-thread support is documented here: [Spring Boot 4.2, virtual threads](https://docs.spring.io/spring-boot/4.2/reference/features/spring-application.html#features.spring-application.virtual-threads). That page says virtual threads need Java 21 or later and that Java 24 or later is strongly recommended. It also says that, once virtual threads are enabled, properties that configure thread pools no longer cap request concurrency, because virtual threads are scheduled on a JVM-wide platform carrier pool.

## Architecture

```mermaid
flowchart LR
  k6[k6] --> tomcat[Lab service]
  tomcat --> db[GET /lab/db]
  tomcat --> http[GET /lab/http]
  tomcat --> fan[GET /lab/fanout]
  tomcat --> pin[GET /lab/pinning]
  db --> hikari[HikariCP]
  hikari --> pg[(Postgres)]
  http --> client[Blocking RestClient]
  fan --> workers[Executor or StructuredTaskScope]
  workers --> client
  client --> stub[Downstream stub]
  hikari --> metrics[Micrometer]
  tomcat --> metrics
  metrics --> prom["/actuator/prometheus"]
  k6 -. scrape .-> prom
```

Request threads:

- Profile `virtual`: Tomcat runs each request on a virtual thread. `server.tomcat.threads.max` does not limit how many requests are in flight.
- Profile `platform`: Tomcat uses its platform pool. `server.tomcat.threads.max` is that cap.

Fan-out (`GET /lab/fanout?strategy=`):

- `executor` follows the profile. Virtual mode uses one virtual thread per call (`fanout-vt-*`). Platform mode uses a fixed platform pool (`fanout-*`, size `lab.fanout.platform-pool-size`).
- `structured` uses `StructuredTaskScope` (JEP 505, preview on JDK 25). Forks are virtual threads (`fanout-sc-*`) even when the request thread is a Tomcat platform thread. That is how the API is specified, not a bug. The scope is opened with `Joiner.allSuccessfulOrThrow()` and a timeout. HTTP errors are returned on each call instead of failing the scope; an unexpected exception or the timeout fails the request. On timeout the scope interrupts the forks and `close()` waits until they finish. The downstream client uses blocking `HttpClient.send`, which throws `InterruptedException`, so that wait ends when the call unblocks.

The downstream client calls `HttpClient.send` on the calling thread. The caller blocks for the response. Interrupt aborts the exchange, so a fan-out timeout can return a platform-pool worker instead of holding it until the read timeout.

`GET /lab/mode` reports the flags the process actually started with, plus the thread that served the request (`virtual`, name, id).

## Layout

```text
service/            lab service (preview enabled)
downstream/         blocking stub: delay, optional concurrency cap, optional virtual threads
load/k6/            one script per scenario
scripts/            run-experiment.sh, Prometheus sampler, summary writer
jfr/                a JFR settings file with a 1 ms pin threshold
results/            gitignored run output, plus a template
```

Endpoints on the lab service:

| Method and path | What it waits on |
| --- | --- |
| `GET /lab/db?delayMs=&pinning=` | One Hikari connection: `SELECT` the Flyway probe row, then `pg_sleep`. `delayMs` is the sleep in milliseconds (default `lab.db.default-delay-ms`, cap 60000). |
| `GET /lab/http?delayMs=&pinning=` | One blocking call to the stub's `GET /delay`. The response status is the stub's status. |
| `GET /lab/fanout?n=&delayMs=&strategy=` | `n` parallel stub calls. `strategy` is `executor` or `structured`. `n` is capped by `lab.fanout.max-calls` (default 64). Non-200 calls make the whole response 502; the body still lists each call and the worker thread. |
| `GET /lab/pinning?delayMs=&mode=` | `Thread.sleep` under the pinning mode. No JDBC and no HTTP, so a JFR recording of this path is only about the lock or the native frame. |
| `GET /actuator/prometheus` | Hikari gauges and timers, JVM thread metrics. |
| `GET /actuator/health` | Includes the database. |

Only `health` is exposed over HTTP by default. This lab also exposes `info`, `metrics`, and `prometheus`, with actuator access set to read-only. The service, the stub, and Postgres listen on `127.0.0.1`. Do not put that on a shared network. Spring Boot tests turn off metric exports unless `management.prometheus.metrics.export.enabled` is true; the lab sets that so `/actuator/prometheus` exists in tests and in a normal run. `delayMs` on `/lab/http` and `/lab/fanout` must be within the downstream read timeout (default 65s, above the 60000 ms delay cap). A larger `delayMs` is rejected with 400 instead of becoming a read-timeout 502.

`pinning` on `/lab/db` and `/lab/http`, and `mode` on `/lab/pinning`, override `lab.pinning.mode` for that request. Values: `none`, `synchronized`, `reentrant-lock`, `native`.

Downstream stub:

| Method and path | What it does |
| --- | --- |
| `GET /delay?ms=` | `Thread.sleep`. Default delay is `stub.latency-ms`. |
| `GET /status` | In-flight calls, the concurrency cap, and whether this request is on a virtual thread. |

If `stub.max-concurrent` is greater than 0, extra calls fail with 429 once the semaphore is full. `stub.acquire-timeout` is how long a call waits for a permit (`0ms` fails immediately). That cap stays off unless you set `STUB_MAX_CONCURRENT`. `stub.virtual-threads` and `stub.tomcat.max-threads` (`STUB_VIRTUAL_THREADS`, `STUB_TOMCAT_MAX_THREADS`) are the stub's own thread mode. For fan-out, when you have not set either knob and the stub's Tomcat pool is smaller than the calls in flight (`VUS * FANOUT_N` for virtual threads or structured fan-out, `FANOUT_PLATFORM_POOL_SIZE` for platform executor fan-out), the experiment script raises the stub pool to that demand so the stub does not silently cap the run. The effective caps are written to `metadata.json`.

## Run a service by hand

JDK 25 on `PATH` (or `JAVA_HOME`), Docker, and the wrapper script.

```bash
docker compose up -d
./mvnw -pl service,downstream -am -DskipTests package

java -jar downstream/target/vtlab-downstream.jar

java --enable-preview --enable-native-access=ALL-UNNAMED \
  -jar service/target/vtlab-service.jar \
  --spring.profiles.active=virtual
```

Use `--spring.profiles.active=platform` for the Tomcat pool. The service process needs `--enable-preview` because the preview compilation marks the module's classes, and `--enable-native-access=ALL-UNNAMED` so the native pinning path can call libc. `./mvnw -pl service spring-boot:run` passes both flags for you.

Postgres in Compose is `localhost:5432`, database `vtlab`, user `vtlab`, password `vtlab`. The stub listens on 8081, the lab service on 8080.

```bash
curl -s localhost:8080/lab/mode
curl -s 'localhost:8080/lab/db?delayMs=50'
curl -s 'localhost:8080/lab/http?delayMs=50'
curl -s 'localhost:8080/lab/fanout?n=4&delayMs=50&strategy=structured'
curl -s 'localhost:8080/lab/pinning?delayMs=50&mode=native'
curl -s localhost:8080/actuator/prometheus | grep hikaricp
```

## Run an experiment

One entry point:

```bash
./scripts/run-experiment.sh <virtual|platform> <db|http|fanout|fanout-structured|pinning>
```

The same thing via make: `make experiment MODE=virtual SCENARIO=db`.

The script starts Postgres if needed, packages both jars (skip with `SKIP_BUILD=1`), refuses to start if port 8080 or 8081 is already taken, starts the stub and the service, runs k6, scrapes Prometheus during the measured window, and writes `results/<timestamp>-<mode>-<scenario>/`. It then stops the two Java processes. It does not stop Postgres. `docker compose down` does.

k6 is `grafana/k6:2.4.0` through Docker with `--network host`, so it can reach `127.0.0.1`. Set `K6_BIN` to a local k6 binary if you would rather not pull the image. Each script has a warmup scenario (`WARMUP`, default 5s) and a measure scenario. Exported latency and the Hikari scrape cover the measure scenario only. k6 fails the run when `http_req_failed` in that scenario is non-zero. Set `EXPECT_HTTP_ERRORS=1` when you want 503s or 429s to count as data instead of a failed run.

```bash
./scripts/run-experiment.sh virtual db
./scripts/run-experiment.sh platform db

HIKARI_MAX_POOL_SIZE=2 VUS=30 ./scripts/run-experiment.sh virtual db
TOMCAT_MAX_THREADS=8 VUS=30 ./scripts/run-experiment.sh platform http

STUB_MAX_CONCURRENT=4 ./scripts/run-experiment.sh virtual http
FANOUT_N=16 FANOUT_PLATFORM_POOL_SIZE=4 ./scripts/run-experiment.sh platform fanout
./scripts/run-experiment.sh virtual fanout-structured

PINNING_MODE=native ./scripts/run-experiment.sh virtual pinning
PINNING_MODE=reentrant-lock ./scripts/run-experiment.sh virtual pinning
```

The pinning scenario defaults `PINNING_MODE` to `synchronized` when you do not set it. Other scenarios default it to `none`.

Knobs the script exports into the process:

| Variable | Default | Effect |
| --- | --- | --- |
| `VUS` | 20 | k6 closed-loop virtual users |
| `DURATION` | 30s | Measured window after warmup (`30s`, `2m`) |
| `WARMUP` | 5s | k6 warmup. Not included in exported stats or Hikari samples |
| `DELAY_MS` | 200 | `delayMs` on every request |
| `FANOUT_N` | 8 | fan-out width |
| `HIKARI_MAX_POOL_SIZE` | 10 | Hikari maximum pool size |
| `HIKARI_MIN_IDLE` | 2 | Hikari minimum idle |
| `HIKARI_CONNECTION_TIMEOUT_MS` | 3000 | How long a request waits for a connection before 503 |
| `TOMCAT_MAX_THREADS` | 50, or below `VUS` for platform `http` | Platform request-thread cap. Ignored for request concurrency when virtual threads are on |
| `FANOUT_PLATFORM_POOL_SIZE` | 20 | Executor fan-out pool in platform mode |
| `PINNING_MODE` | none | `none`, `synchronized`, `reentrant-lock`, `native`. Passed on `/lab/pinning` |
| `STUB_MAX_CONCURRENT` | 0 | 0 means no stub semaphore. Not set for you |
| `STUB_TOMCAT_MAX_THREADS` | 50, or fan-out demand if you did not set it | Stub platform pool |
| `STUB_VIRTUAL_THREADS` | false | Stub `spring.threads.virtual.enabled` |
| `EXPECT_HTTP_ERRORS` | 0 | Set to `1` to keep a run that returns 503 or 429 |
| `JFR` | 0 | Set to `1` to write `pinning.jfr` in the run directory |

Each run directory contains `summary.md` (p50, p95, p99, throughput, error rate, peak Hikari active and pending), `k6-summary.json`, `metrics.csv`, `prometheus-last.txt`, and the two Java logs. `results/template.md` is a blank comparison table. Copy into it after you have run the experiment yourself. Findings below already contains the 2026-12-30 runs.

## What to look at

Prometheus names, scraped from `/actuator/prometheus`:

- `hikaricp_connections_active`, `hikaricp_connections_idle`, `hikaricp_connections_pending` for pool `vtlab`
- `hikaricp_connections_acquire_seconds_sum` and `_count` for connection acquire time. `summary.md` reports the change in that pair across the measure window, not the process-lifetime totals. Percentiles for the same timer are enabled at 0.5, 0.95, and 0.99
- `jvm_threads_live_threads` and `jvm_threads_states_threads`

The same series exist as JSON under `/actuator/metrics/hikaricp.connections.active` (and `idle`, `pending`, `hikaricp.connections.acquire`).

`jvm_threads_live` comes from `ThreadMXBean` and counts platform threads, including the carrier threads the virtual-thread scheduler mounts. It does not count virtual threads. A quiet live-thread number in virtual mode is expected; it is not "there is no concurrency". Pool pressure shows up on the Hikari gauges. In platform mode the same gauge moves when Tomcat and the fan-out pool create platform threads.

A full Hikari pool with virtual threads still queues callers. Those waiters are `hikaricp_connections_pending`. When `HIKARI_CONNECTION_TIMEOUT_MS` elapses the request fails with 503 and title "Database connection pool exhausted". Virtual threads do not add database connections.

Carrier parallelism defaults to the number of processors. The native pinning path occupies a carrier for the whole blocking call. Enough of those and other virtual threads stop making progress even if Hikari still has idle connections. That is a different bottleneck from pending connections, and JFR is how you see it.

## Pinning and JFR

JEP 491 (delivered in JDK 24) changed object monitors so a virtual thread releases its carrier when it blocks inside `synchronized`, when it blocks to enter a monitor, and when it waits in `Object.wait`. This lab is on JDK 25, so that change is in effect. Replacing `synchronized` with `ReentrantLock` is no longer required to avoid pinning. JEP 491 also removed `jdk.tracePinnedThreads`; setting it does nothing.

The JEP's remaining cases are not the monitor. A virtual thread stays pinned when it is in native code (a `native` method or the Foreign Function & Memory API) and that native code calls back into Java that then blocks: parks, blocks entering a monitor, or waits in `Object.wait`. The native frame cannot be unmounted safely. JFR records `jdk.VirtualThreadPinned` for that, and the event includes why the thread was pinned and which carrier it was on. The JEP also lists three rarer cases it left as future work, all of them a native or VM frame rather than `synchronized`:

- the virtual thread blocks while loading a class to resolve a symbolic reference
- the virtual thread blocks inside a class initializer
- the virtual thread waits in the VM for another thread to finish initializing a class

On JDK 25 the event's `pinnedReason` for the native-callback case is `Native or VM frame on stack`. A `Thread.sleep` in that callback reports `blockingOperation` `LockSupport.park`. `PinningJfrTest` asserts both, and asserts that a sleep inside `synchronized` or a `ReentrantLock` does not record the event.

The four modes in `BlockingPin` are there so you can separate those facts under load:

- `none`: the blocking call only
- `synchronized`: one shared monitor around the call. On this JDK it should not pin. It still serializes every request that uses it, which is lock contention
- `reentrant-lock`: the same critical section with a `ReentrantLock`, which has not pinned on any JDK that has virtual threads
- `native`: the call runs inside a libc `qsort` upcall (FFM). This is the case that still pins. It needs a libc that exports `qsort` (Linux and macOS)

`GET /lab/pinning` sleeps under the mode you set. `pinning=native` (or the others) on `/lab/db` and `/lab/http` wraps the real I/O, so a pinned request also holds a Hikari connection or a downstream call.

JDK 25's `default.jfc` and `profile.jfc` enable `jdk.VirtualThreadPinned` with a threshold of 20 ms. Shorter sleeps will not show up in those profiles. `jfr/virtual-thread-pinned.jfc` sets the threshold to 1 ms and records only that event. Use a `delayMs` above the threshold you actually configured.

`JFR=1` starts the service with that settings file and writes the recording into the run directory when the JVM exits:

```bash
JFR=1 PINNING_MODE=native ./scripts/run-experiment.sh virtual pinning
jfr print --events jdk.VirtualThreadPinned results/<run>/pinning.jfr
```

The pinning script calls `/lab/pinning?mode=` with `PINNING_MODE`. The event is only emitted for virtual threads. A platform-profile run of the native path blocks a Tomcat thread in the upcall and does not produce `jdk.VirtualThreadPinned`. Read `pinnedReason`, `carrierThread`, and the stack. The stack for `native` goes through `NativeCallbackPin.compare`.

## Experiments to try

1. Database pool. Run `db` in both modes with the default pool, then with `HIKARI_MAX_POOL_SIZE` below `VUS`. Compare p99, error rate, and `hikaricp_connections_pending`. The pool, not the thread type, caps how many `pg_sleep` calls can run at once. Add `EXPECT_HTTP_ERRORS=1` when you expect connection-timeout 503s; otherwise k6 fails the run.
2. Request threads. `./scripts/run-experiment.sh platform http` defaults `TOMCAT_MAX_THREADS` below `VUS` and prints both numbers in `summary.md`. Run the same `VUS` in virtual mode. The platform pool should show up as a concurrency cap. The virtual run should not, until something else saturates.
3. Downstream limit. Set `STUB_MAX_CONCURRENT` (and, separately, `STUB_TOMCAT_MAX_THREADS` with `STUB_VIRTUAL_THREADS=false`). 429s from the stub mean the bottleneck moved off the lab service. Set `EXPECT_HTTP_ERRORS=1` so those 429s do not fail the script. Repeat with `STUB_VIRTUAL_THREADS=true`.
4. Pinning versus contention. `JFR=1` with virtual mode, scenario `pinning`, `PINNING_MODE` of `synchronized`, then `reentrant-lock`, then `native`. `synchronized` and `reentrant-lock` should show no `jdk.VirtualThreadPinned` and should still collapse throughput, because one lock is shared by every request. `native` should record pin events. Then run `db` with `PINNING_MODE=native` so each request pins a carrier and holds a connection.
5. Fan-out. Raise `FANOUT_N`. Compare platform `fanout` with a small `FANOUT_PLATFORM_POOL_SIZE`, virtual `fanout`, and `fanout-structured` in both modes. Structured workers stay virtual in platform mode; the caller is still a Tomcat platform thread. Check the `worker.virtual` field in a single response before you trust a load-test graph.
6. Acquire timeout. Lower `HIKARI_CONNECTION_TIMEOUT_MS` on a saturated `db` run and watch 503s (`EXPECT_HTTP_ERRORS=1`). Raise it and watch `hikaricp_connections_pending` instead of errors. Same pool, different symptom.

## Tests and CI

`./mvnw verify` needs Docker. Testcontainers starts Postgres. Integration tests start the service in both thread modes and call each endpoint. Virtual mode must report `thread.virtual == true` on the request. Platform mode must report a Tomcat `http-nio-*` thread, and executor fan-out workers must be platform threads named `fanout-*`. Structured fan-out workers must be virtual threads in both modes. `PinningJfrTest` is the JFR check described above; it does not need Docker.

`HikariPoolLimitIT` sets the pool size to 2 (Flyway needs a connection of its own while migrating, so a pool of 1 does not start), holds both connections, and asserts that Hikari's active gauge stays at 2 while the pending gauge is at least 1. It does not assert a latency. The hold endpoints (`/lab/internal/arm`, `/lab/internal/hold-connection`, `/lab/internal/release-connections`, `GET /lab/internal/holding`) exist only when `lab.gate.enabled=true`, which the test sets and the default configuration does not.

GitHub Actions runs `./mvnw verify` on JDK 25. It does not run k6. Workflow actions are pinned to commit SHAs. Dependabot watches Maven and GitHub Actions.

## Findings

These numbers come from `./scripts/run-experiment.sh` on 2026-12-30. They were measured on a shared cloud VM, not on a dedicated lab machine. `results/template.md` is still a blank table for later runs.

### Environment

- Date: 2026-12-30 (UTC).
- CPU: 4 cores, Intel Xeon, 1 thread per core, KVM guest.
- RAM: 15.6 GiB (`MemTotal`).
- JDK: OpenJDK 25.0.5.1 (`25.0.5.1+2-1-24.04.1-Ubuntu`).
- Spring Boot: 4.2.0.
- HikariCP: 7.1.0 (from `BOOT-INF/lib/HikariCP-7.1.0.jar`).
- Postgres: 16.16 (`postgres:16-alpine` from Compose).
- k6: 2.4.0 (`grafana/k6:2.4.0` through Docker, `--network host`).
- Load generator, lab service, downstream stub, and Postgres all ran on the same VM.

Limits of the test: shared cloud VM; k6 on the same machine as the service; closed-loop constant VUs; `pg_sleep` and `Thread.sleep` as simulated I/O; 5 s warmup and 30 s measure window; one or two runs per configuration, not a long soak.

k6 `summary.md` latency, throughput, and request counts below are the values `write_run_summary.py` wrote. The exported `k6-summary.json` in these runs contained `http_req_failed{scenario:measure}`, but not `http_req_duration{scenario:measure}` or `http_reqs{scenario:measure}`. The writer therefore fell back to the whole-test rollup, which includes the 5 s warmup. Hikari peaks and acquire means are from the Prometheus scrape of the measure window. Measure-window request counts from `k6.log` (`http_req_failed{scenario:measure}`) are listed next to the rollup throughput so the 30 s window is visible. Error rate was 0 on every run reported here.

Default knobs unless a command says otherwise: `VUS=20`, `DURATION=30s`, `WARMUP=5s`, `DELAY_MS=200`, `HIKARI_MAX_POOL_SIZE=10`, `HIKARI_CONNECTION_TIMEOUT_MS=3000`, `PINNING_MODE=none`, `STUB_MAX_CONCURRENT=0`, `STUB_VIRTUAL_THREADS=false`. After the first package, later runs used `SKIP_BUILD=1`.

### Database pool: virtual vs platform

Commands, each run twice:

```bash
JFR=1 ./scripts/run-experiment.sh virtual db
JFR=1 ./scripts/run-experiment.sh platform db
```

`VUS=20`, pool size 10, `delayMs=200`, platform Tomcat max 50. Two runs per mode.

| run | mode | p50 ms | p99 ms | throughput rps | measure reqs | error rate | Hikari active peak | Hikari pending peak | acquire mean s | jdk.VirtualThreadPinned |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 20261230T204136Z | virtual | 403.42 | 604.38 | 48.76 | 1488 | 0 | 10 | 10 | 0.201085 | 1 |
| 20261230T204310Z | virtual | 403.33 | 552.72 | 48.73 | 1488 | 0 | 10 | 10 | 0.200934 | 0 |
| 20261230T204228Z | platform | 403.25 | 566.41 | 48.74 | 1489 | 0 | 10 | 10 | 0.200868 | 0 (platform threads) |
| 20261230T204351Z | platform | 403.17 | 603.34 | 48.75 | 1489 | 0 | 10 | 10 | 0.200896 | 0 (platform threads) |

What moved: Hikari active sat at the pool cap of 10, pending peaked at 10, and mean acquire time was about 201 ms, one `pg_sleep` wait. p50 sat near 403 ms, which is the 200 ms sleep plus that queue wait. Throughput sat near 49 rps, close to 10 connections / 0.2 s.

What did not move: thread mode. Virtual and platform runs matched on p50, throughput, error rate, pool peaks, and acquire time. p99 differed by tens of milliseconds between repeats of the same mode, so those p99 gaps are noise at this sample size. `jvm_threads_live` peaked at 25 in virtual mode and 58 in platform mode; that gauge counts platform threads, including carriers, and does not count virtual threads.

The bottleneck was the Hikari pool. Virtual threads did not add connections. The 3 s acquire timeout was longer than the observed wait, so requests queued instead of failing. The single `jdk.VirtualThreadPinned` event on the first virtual db run lasted 1.48 ms, with `pinnedReason` `Freeze or preempt failed (2)` and `blockingOperation` `Contended monitor enter`, on a Spring handler-mapping frame. The second virtual db run recorded 0 pin events. Neither recording showed pins on the JDBC path.

### Request threads: virtual vs platform HTTP

Same `VUS=20`. Platform `http` used the script default `TOMCAT_MAX_THREADS=10`, which is below VUS. One run each.

```bash
./scripts/run-experiment.sh virtual http
./scripts/run-experiment.sh platform http
```

| mode | tomcat max | p50 ms | p99 ms | throughput rps | measure reqs | error rate | Hikari active peak | Hikari pending peak |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| virtual | 50 (does not cap virtual request concurrency) | 202.29 | 226.36 | 97.69 | 2960 | 0 | 0 | 0 |
| platform | 10 | 406.47 | 652.44 | 48.39 | 1480 | 0 | 0 | 0 |

What moved: with virtual threads, p50 stayed near the 200 ms stub delay and throughput was about 98 rps, close to 20 VUs / 0.2 s. With 10 Tomcat platform threads, p50 rose to about 406 ms and throughput fell to about 48 rps, close to 10 / 0.2 s. p99 rose from 226 ms to 652 ms.

What did not move: error rate stayed 0. Hikari stayed idle; this path does not borrow a connection. The stub Tomcat pool stayed at 50, above VUS 20, so the stub was not the cap.

The bottleneck in platform mode was Tomcat's request-thread pool. Virtual threads removed that cap for this offered load.

### Fan-out

`VUS=20`, `FANOUT_N=8`, `DELAY_MS=200`. Platform fan-out used a small executor. Virtual executor and virtual structured fan-out used the defaults. The script raised the stub Tomcat pool to 160 on the virtual fan-out runs so the stub would not cap 20 * 8 in-flight calls. One run each.

```bash
FANOUT_N=8 FANOUT_PLATFORM_POOL_SIZE=4 ./scripts/run-experiment.sh platform fanout
FANOUT_N=8 ./scripts/run-experiment.sh virtual fanout
FANOUT_N=8 ./scripts/run-experiment.sh virtual fanout-structured
```

| mode | scenario | pool / workers | stub Tomcat max | p50 ms | p99 ms | throughput rps | measure reqs | error rate |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| platform | fanout (`executor`) | `FANOUT_PLATFORM_POOL_SIZE=4` | 50 | 8113.79 | 15534.12 | 1.99 | 74 | 0 |
| virtual | fanout (`executor`) | one virtual thread per call | 160 | 201.76 | 289.93 | 96.84 | 2965 | 0 |
| virtual | fanout-structured | `StructuredTaskScope` virtual forks | 160 | 201.43 | 304.77 | 96.83 | 2970 | 0 |

What moved: platform executor fan-out with 4 workers queued. Each request needs 8 stub calls of 200 ms, and 20 VUs offer 160 calls against 4 workers. p50 was 8.1 s and throughput was about 2 rps. Virtual executor fan-out and virtual structured fan-out both kept p50 near 201 ms and throughput near 97 rps, the same shape as virtual `http`. Structured and executor virtual fan-out matched each other on p50 and throughput; p99 was 290 ms vs 305 ms.

What did not move: error rate stayed 0. Hikari stayed idle. The stub concurrency semaphore stayed off.

The bottleneck in the platform run was the 4-thread fan-out executor, shared by every request. Virtual threads moved that work off a small platform pool. Structured concurrency did not change throughput relative to virtual executor fan-out in this configuration.

### Pinning versus lock contention

Optional comparison, virtual mode, `GET /lab/pinning`, `DELAY_MS=200`, `VUS=20`, JFR on. One run each.

```bash
JFR=1 PINNING_MODE=synchronized ./scripts/run-experiment.sh virtual pinning
JFR=1 PINNING_MODE=native ./scripts/run-experiment.sh virtual pinning
```

| PINNING_MODE | p50 ms | p99 ms | throughput rps | measure reqs | error rate | jdk.VirtualThreadPinned |
| --- | --- | --- | --- | --- | --- | --- |
| synchronized | 4005.38 | 7483.68 | 4.48 | 150 | 0 | 4 |
| native | 1007.06 | 1710.18 | 19.26 | 596 | 0 | 713 |

`synchronized`: throughput near 5 rps and p50 near 4.0 s match one shared monitor around a 200 ms sleep with 20 waiters (20 * 0.2 s). The 4 pin events all lasted 1.07-2.47 ms, with `pinnedReason` `Freeze or preempt failed (2)` and `blockingOperation` `Contended monitor enter`, on class-loading and Spring MVC frames at the start of the recording. None of those stacks went through the `synchronized` sleep. On this JDK the sleep inside `synchronized` did not pin; the shared lock still serialized the requests.

`native`: 712 of 713 pin events had `pinnedReason` `Native or VM frame on stack` and `blockingOperation` `LockSupport.park`, with stacks through `NativeCallbackPin.compare` and `Thread.sleep`. Durations reached 201 ms. Throughput near 19 rps and p50 near 1.0 s match 4 carrier threads each held for the 200 ms sleep (4 / 0.2 s, and 20 VUs / 4 * 200 ms). The remaining pin event was a 1.45 ms class-loading monitor enter of the same kind seen on the other virtual runs.

What moved: `synchronized` collapsed throughput by lock contention without pinning the sleep. `native` pinned carriers, so the carrier pool of 4 became the cap. Hikari stayed idle on both runs; this path does not use JDBC.

### What the runs show

Virtual threads helped when the limit was request threads or fan-out workers: `http` with Tomcat max 10, and fan-out with a 4-thread platform executor. They did not help `db` when Hikari max was 10 and VUS was 20: both modes queued on the pool, with pending connections and ~201 ms acquire time. A shared `synchronized` lock capped virtual-thread throughput without pinning the sleep. The native FFM callback did pin, and with 4 cores that pin showed up as a carrier-pool cap near 20 rps.

These are short closed-loop runs on one shared VM. Repeat them on the machine you care about before treating the absolute latencies as capacity numbers.

## References

- [JEP 444: Virtual Threads](https://openjdk.org/jeps/444)
- [JEP 491: Synchronize Virtual Threads without Pinning](https://openjdk.org/jeps/491)
- [JEP 505: Structured Concurrency (Fifth Preview)](https://openjdk.org/jeps/505)
- [Structured Concurrency, JDK 25](https://docs.oracle.com/en/java/javase/25/core/structured-concurrency.html)
- [`StructuredTaskScope`, JDK 25](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/concurrent/StructuredTaskScope.html)
- [Spring Boot 4.2, virtual threads](https://docs.spring.io/spring-boot/4.2/reference/features/spring-application.html#features.spring-application.virtual-threads)
- [Spring Boot 4.2, metrics](https://docs.spring.io/spring-boot/4.2/reference/actuator/metrics.html)
