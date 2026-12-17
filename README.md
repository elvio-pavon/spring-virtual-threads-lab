# spring-virtual-threads-lab

Do virtual threads help an I/O-bound Spring Boot service, and when they do not, where does the bottleneck move?

The service spends its time waiting: on Postgres (`pg_sleep` while holding a pooled connection), on a slow HTTP stub, or on many of those HTTP calls at once. Two configurations serve the same endpoints. One turns on `spring.threads.virtual.enabled=true`. The other keeps Tomcat's platform thread pool and a fixed executor for fan-out. A k6 script records latency, throughput, and errors, and a second script samples Hikari and JVM thread metrics while the run is in progress.

This repository does not ship measured results. `results/` has a template and a place for your runs. The Findings section at the bottom is empty on purpose.

## Stack

- JDK 25 (current LTS). Structured concurrency is still a preview API on this release (JEP 505). The service module is compiled with `--enable-preview`. The downstream stub is not.
- Spring Boot 3.5.16, the latest 3.x line on Maven Central. Spring Boot 4 is a later major; this lab stays on 3.x.
- Maven Wrapper, Flyway, HikariCP, Postgres 16 (Docker Compose for experiments, Testcontainers for tests).
- Micrometer Prometheus via Actuator.
- k6 2.4.0 for the load scripts. WireMock is used only inside the service's integration tests. The runnable downstream is a second small Spring Boot app.

Spring Boot's virtual-thread support is documented here: [Spring Boot 3.5, virtual threads](https://docs.spring.io/spring-boot/3.5/reference/features/spring-application.html#features.spring-application.virtual-threads). That page says virtual threads need Java 21 or later and that Java 24 or later is strongly recommended. It also says that, once virtual threads are enabled, properties that configure thread pools no longer cap request concurrency, because virtual threads are scheduled on a JVM-wide platform carrier pool.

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

Each run directory contains `summary.md` (p50, p95, p99, throughput, error rate, peak Hikari active and pending), `k6-summary.json`, `metrics.csv`, `prometheus-last.txt`, and the two Java logs. `results/template.md` is a blank comparison table. Copy into it, or into Findings, only after you have run the experiment yourself.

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

(empty)

After your runs, write what moved and what did not: request threads, the Hikari pool, the stub, lock contention, carrier pinning. Put the numbers next to the configuration that produced them. The template in `results/template.md` is a reasonable shape.

## References

- [JEP 444: Virtual Threads](https://openjdk.org/jeps/444)
- [JEP 491: Synchronize Virtual Threads without Pinning](https://openjdk.org/jeps/491)
- [JEP 505: Structured Concurrency (Fifth Preview)](https://openjdk.org/jeps/505)
- [Structured Concurrency, JDK 25](https://docs.oracle.com/en/java/javase/25/core/structured-concurrency.html)
- [`StructuredTaskScope`, JDK 25](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/concurrent/StructuredTaskScope.html)
- [Spring Boot 3.5, virtual threads](https://docs.spring.io/spring-boot/3.5/reference/features/spring-application.html#features.spring-application.virtual-threads)
- [Spring Boot 3.5, metrics](https://docs.spring.io/spring-boot/3.5/reference/actuator/metrics.html)
