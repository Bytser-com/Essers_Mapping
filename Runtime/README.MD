# H.Essers — Generic Runtime Engine (`Runtime`)

The **Runtime** microservice is a Java 21 / Spring Boot 4 backend in the Runtime Stage of the H.Essers Mapping Platform. It fetches customer interface files from `sftp-runtime`, converts them to H. Essers XML in parallel across multiple Kubernetes replicas without duplicate handling, and exposes operational metrics for Prometheus/Grafana.

---

## Architecture & Multi-Instance Safety

`runtime-backend` runs with **3 to 5 concurrent replicas** in Kubernetes (`readOnlyRootFilesystem: true`) without requiring a shared database or message broker:

1. **Adaptive Drain-Loop + Bounded Candidate Buffer (`InterfacePoller` + `CandidateBuffer` + `InterfaceWorker`):**
   - Discovered incoming candidates are streamed via `SftpClient.openDir`/`listDir` up to `RUNTIME_POLLER_MAX_SCAN_ENTRIES` (default `500`) across customers in fair round-robin order and kept in a local TTL-bounded work queue (`RUNTIME_POLLER_CANDIDATE_BUFFER_TTL_MS`, default `15000 ms`) so workers claim subsequent files without O(N²) full-directory re-scans.
   - Candidates are shuffled within bounded FIFO windows (`RUNTIME_POLLER_CLAIM_SHUFFLE_WINDOW`, default `32`) so multiple Kubernetes replicas do not collide on the exact same first file.
   - When `incoming/` is empty, pods sleep for `baseIntervalMs + random(0..maxJitterMs)` (default `5000 ms` + up to `1500 ms` jitter) to prevent synchronized polling spikes (*thundering herd*).
   - When all worker slots are occupied (`WORKERS_BUSY`), the poller **skips SFTP directory scans** and wakes up event-driven as soon as a worker finishes and releases a slot (while refreshing `runtime_sftp_backlog_files` once per `baseIntervalMs` for KEDA).
   - Implements Spring `SmartLifecycle` at phase `Integer.MAX_VALUE` so polling stops before the SFTP session pool and worker executor shut down.
2. **Bounded Parallel Worker Pool + Backpressure:**
   - Each pod runs up to `RUNTIME_WORKER_CONCURRENCY` (default `4` locally, `12` in Kubernetes) parallel Java 21 virtual-thread workers gated by a `Semaphore`.
   - `DefaultSftpSessionFactory(false)` wrapped in `CachingSessionFactory` (`poolSize = max(4, workerConcurrency + 2)`, `testSession = false`) opens dedicated SSH connections across `sftp-runtime` replicas without paying a per-borrow `testSession` round-trip; `SftpSessionRetrySupport` transparently evicts dead sessions via `session.dirty()` and retries once on transport errors.
   - Transient `RuntimeStorageException` (on `sftp-runtime`) and `SharedStorageException` (on `sftp-shared`) errors are **not** quarantined into `error/`; files remain in `processing/` for stale-claim recovery. Only permanent failures (empty/invalid XML, missing mapping package, or size-limit exceeded) move a file to `error/`.
3. **Atomic Claim, Zero-Copy Sizing & Date-Partitioned Archive (`SftpRuntimeInterfaceStorage`):**
   - Files are claimed atomically via SFTP `rename` into `processing/<filename>.<claimedEpochMs>.<token>.processing` (6-char hex token). Only one pod can win the kernel-level rename.
   - Stale-claim recovery inspects the embedded `<claimedEpochMs>` timestamp rather than POSIX `mtime` (which SFTP `rename` does not update), preventing active files from being stolen during backlogs longer than `RUNTIME_POLLER_STALE_CLAIM_TIMEOUT_MS` (default `5 min`).
   - XML payloads are pre-sized from SFTP `stat()` and streamed into a zero-copy exact-sized buffer capped at `SFTP_RUNTIME_MAX_FILE_SIZE_BYTES` (default `25 MiB`) to cut peak heap in half and prevent OOM poison-pill crash loops while staying compatible with `readOnlyRootFilesystem: true`.
   - When `SFTP_RUNTIME_PARTITION_PROCESSED_BY_DATE=true` (enabled in Kubernetes), converted H. Essers XML files are atomically written via a `.converted.tmp` staging file in `processing/`, renamed into UTC daily subdirectories (`processed/YYYY-MM-DD/`) using collision-free naming, and the original claimed source file is removed in the same SFTP session.
   - **At-least-once processing with idempotent delivery:** Because SFTP has no multi-operation transaction across `rename(temp -> processed)` and `remove(claimed)`, a pod crash or prolonged network outage between those two steps leaves the original claim in `processing/` so stale-claim recovery will re-process the file; the re-delivery gets the same UTC date partition and name (upload time + content hash) and is skipped (transient session drops immediately after `rename` are retried once on a fresh session to remove the claim without duplicating output). So `processed/` holds each converted upload once.
   - Hidden dotfiles (e.g. `.order.xml`), symlinks, and filenames with control characters are ignored; per-customer SFTP errors are isolated so one broken directory cannot block other customers.
4. **Mapping Package Resolution, Pluggable Format Conversion & SFTP Delivery (`InterfaceProcessor` + `InterfaceConverter` + `ConvertedInterfaceDispatcher`):**
   - `MappingInterfaceProcessor` fetches the customer's active mapping package via `MappingPackageStorage` (`sftp-shared`), caches parsed v3.0/v1.0 `MappingPackageDefinition` rules per active JSON instance, detects the actual file type via magic bytes (`FileTypeDetector`), selects a matching `InterfaceConverter` bean based on `meta.input_format` or detected type, converts to H. Essers XML, and hands the result to `SftpConvertedInterfaceDispatcher` to atomically deliver the `.xml` output into `processed/` on `sftp-runtime`.
   - `XmlConversionEngine` is the default `InterfaceConverter` implementation (with compiled `TargetNodeTemplate` caching). Supporting additional input formats (such as EDI or PDF) only requires registering a new `InterfaceConverter` Spring bean (and optionally tuning `SFTP_RUNTIME_ALLOWED_EXTENSIONS`); format errors extending `InvalidInterfaceInputException` or `InterfaceConversionException` are automatically classified as expected business rejections in `FailureReasons`.
   - `SftpMappingPackageStorage` uses dedicated SSH connections (`DefaultSftpSessionFactory(false)`), direct-path SFTP reads (2 round-trips on cache miss), stale-session retry, and a bounded TTL + LRU-evicting `SingleFlightTtlCache` (`SFTP_SHARED_CACHE_TTL_MS`, default `30000 ms`) so bursts of customer XML files reuse the fetched `MPackage.json`.

---

## SFTP Folder Layout (`sftp-runtime`)

Under `SFTP_RUNTIME_REMOTE_DIR` (default `/`), every stage has its own top-level folder with the
same `<customer>/<message-type>/` structure underneath:

```text
/
├── incoming/<customer>/<message-type>/     # customer drops interface files here (ignores .tmp/.part/dotfiles)
├── processing/<customer>/<message-type>/   # atomically claimed: <file>.<epochMs>.<token>.processing (removed when empty)
├── processed/<customer>/<message-type>/    # converted H. Essers XML as <name>_<date>_<time>_<hash>.xml
└── error/<customer>/<message-type>/<name>_<date>_<time>/  # one folder per failed file + its .error.txt
```

Example: `/incoming/nouryon/inbound/order_1.xml` ends up in
`/processed/nouryon/inbound/order_1_2026-12-10_15-51-03_3f9a2c.xml`, or on failure in
`/error/nouryon/inbound/order_1_2026-12-10_15-51-03/` together with `order_1.xml.error.txt`. The time is
Belgian time (Europe/Brussels) without `:`, so files can also be downloaded to Windows; the `timestamp=`
inside the `.error.txt` stays in UTC. In `processed/` the time is the upload time (when the file arrived in
`incoming/`) and `3f9a2c` is the start of the SHA-256 of the converted XML, so the name identifies the
upload: when the same upload is delivered again (after a crash before its claim was removed), the
Runtime sees that name already exists, skips the delivery, removes the claim and logs
`event=interface_already_delivered`. Two uploads with the same name only get the same result name when
they arrive in the same second with identical content, and then they are the same interface. Customers often send files with the same name (e.g. `interface.xml`),
so a name is never overwritten: when it is already taken (same file in the same second), `_2`, `_3`, ...
is added. The Runtime checks this itself before every rename, because SFTPGo overwrites an existing target
on rename instead of refusing it.

Keeping the stages apart allows SFTP permissions per stage: customers only need write access to
`incoming/` (and read access to their own `processed/` and `error/`), while `processing/` stays
internal to the Runtime. The Runtime creates missing `processing/`, `processed/` and `error/` folders
on first use, and removes `processing/<customer>/<message-type>/` (and `processing/<customer>/`) again as
soon as they are empty, so no empty folders pile up; `incoming/<customer>/<message-type>/` is created when the customer is onboarded.

**Requirement:** claiming relies on an atomic, exclusive SFTP `rename` (as SFTPGo on Linux provides).
On a Windows/NTFS-backed SFTP server two replicas can claim the same file, which is why the
high-volume `RuntimePipelineSftpIT` only runs on Linux.

---

## Configuration (Environment Variables)

All settings are configured via environment variables (see the root `.env.example`). Never commit real credentials or `.env` files.

| Variable | Default | Description |
|---|---|---|
| `RUNTIME_SERVER_PORT` | `8080` | HTTP port for Actuator health and Prometheus metrics |
| `SFTP_SHARED_CACHE_TTL_MS` | `30000` | In-memory TTL cache for resolved active mapping packages (`0` disables caching) |
| `SFTP_RUNTIME_HOST` | `localhost` | Hostname of `sftp-runtime` |
| `SFTP_RUNTIME_PORT` | `2223` | SFTP port (`22` in Kubernetes, `2223` locally via Docker) |
| `SFTP_RUNTIME_USER` | `runtimeuser` | SFTP username |
| `SFTP_RUNTIME_PASSWORD` | *(empty — set in `.env` / K8s Secret)* | SFTP password (always redacted in logs/toString) |
| `SFTP_RUNTIME_PRIVATE_KEY` | *(empty)* | Optional Spring resource path to SSH private key |
| `SFTP_RUNTIME_PRIVATE_KEY_PASSPHRASE` | *(empty)* | Optional passphrase for encrypted private key (always redacted) |
| `SFTP_RUNTIME_REMOTE_DIR` | `/` | Root containing the `incoming/`, `processing/`, `processed/` and `error/` stage folders |
| `SFTP_ALLOW_UNKNOWN_KEYS` | `false` | Secure-by-default; set `true` in local `.env` or provide `SFTP_KNOWN_HOSTS` |
| `SFTP_KNOWN_HOSTS` | *(empty)* | Optional Spring resource path to SSH `known_hosts` file |
| `SFTP_RUNTIME_SESSION_WAIT_TIMEOUT_MS` | `10000` | Max wait time in ms to borrow a pooled SFTP session |
| `SFTP_RUNTIME_CONNECT_TIMEOUT_MS` | `10000` | SSH/SFTP connect & socket timeout in ms |
| `SFTP_RUNTIME_MAX_FILE_SIZE_BYTES` | `26214400` | Max incoming payload size in bytes (`25 MiB`); larger files move to `error/` |
| `SFTP_RUNTIME_ALLOWED_EXTENSIONS` | *(empty — all non-staging files)* | Optional comma-separated incoming file extension filter (e.g. `.xml,.edi`); empty accepts all non-staging files via magic-byte `FileTypeDetector`. Output in `processed/` always uses `.xml` |
| `SFTP_RUNTIME_PARTITION_PROCESSED_BY_DATE` | `false` (`true` in K8s) | Partition `processed/` into `processed/YYYY-MM-DD/` UTC subdirectories |
| `RUNTIME_POLLER_ENABLED` | `true` | Enable/disable background SFTP polling |
| `RUNTIME_POLLER_BASE_INTERVAL_MS` | `5000` | Idle polling interval when `incoming/` is empty |
| `RUNTIME_POLLER_MAX_JITTER_MS` | `1500` | Maximum random jitter added to idle/recovery delays (`0` disables) |
| `RUNTIME_POLLER_MIN_FILE_AGE_MS` | `3000` | Minimum file age before claiming (avoids partial uploads) |
| `RUNTIME_WORKER_CONCURRENCY` | `4` (`12` in K8s) | Max parallel interface workers per pod |
| `RUNTIME_POLLER_MAX_SCAN_ENTRIES` | `500` | Max eligible incoming interface files buffered per streaming SFTP scan |
| `RUNTIME_POLLER_CLAIM_SHUFFLE_WINDOW` | `32` | FIFO window size shuffled per pod to minimize multi-replica claim collisions (`0` disables) |
| `RUNTIME_POLLER_CANDIDATE_BUFFER_TTL_MS` | `15000` | Max age of locally buffered candidates before re-scanning SFTP (`0` disables buffering) |
| `RUNTIME_POLLER_STALE_CLAIM_TIMEOUT_MS` | `300000` | Claim age after which stuck `processing/` files return to `incoming/` |
| `RUNTIME_POLLER_STALE_RECOVERY_INTERVAL_MS` | `60000` | Interval for stale-claim recovery scans |
| `RUNTIME_POLLER_SHUTDOWN_AWAIT_SECONDS` | `20` (`25` in K8s) | Shared graceful shutdown budget (kept below K8s `terminationGracePeriodSeconds: 35`) |
| `RUNTIME_POLLER_INSTANCE_ID` | `${HOSTNAME}` or random | Pod/instance identifier used in poller logs (capped at 64 chars) |

---

## Observability & Prometheus Metrics

Spring Boot Actuator exposes `/actuator/health`, `/actuator/health/readiness`, `/actuator/health/liveness`, and `/actuator/prometheus`:

- `runtime_sftp_backlog_files` — Gauge of ready XML files waiting in `incoming/` (**aggregate across replicas with `max(runtime_sftp_backlog_files)`**, never `sum()`, because every pod observes the shared SFTP backlog).
- `runtime_workers_active` — Gauge of active parallel workers in the pod.
- `runtime_files_processed_total` — Counter of successfully processed interfaces.
- `runtime_files_failed_total` — Counter of failed interfaces moved to `error/`.
- `runtime_poller_errors_total` — Counter of failed SFTP poll or stale-recovery cycles.
- `runtime_storage_errors_total` — Counter of transient SFTP storage errors in workers during `tryClaimAndRead`, `deliverConvertedToProcessed`, or `sftp-shared` package lookups.
- `runtime_file_processing_duration_seconds` — Timer recording end-to-end processing latency per claimed file.

### Kubernetes Infra Alignment & High-Volume Readiness

The Kubernetes manifests in `Kubernetes/` are aligned for backlog-driven autoscaling and high-volume SFTP bursts:
1. `common-config` sets `SFTP_RUNTIME_REMOTE_DIR=/`, `SFTP_ALLOW_UNKNOWN_KEYS=true`, `RUNTIME_WORKER_CONCURRENCY=12`, `RUNTIME_POLLER_MAX_SCAN_ENTRIES=500`, `RUNTIME_POLLER_CLAIM_SHUFFLE_WINDOW=32`, and `SFTP_RUNTIME_PARTITION_PROCESSED_BY_DATE=true`.
2. `essers-mapping-runtime` `ServiceMonitor` scrapes `runtime-backend` on `/actuator/prometheus` every `15s`, feeding Prometheus alerts (`RuntimeSftpBacklogHigh`, `RuntimeSftpBacklogCritical`, `PvcInodesHigh`, etc.) and KEDA `ScaledObject` (`runtime-backend-scaler`) autoscaling on `max(runtime_sftp_backlog_files)` + CPU/Memory.
3. `runtime-backend` uses HTTP Actuator probes (`/actuator/health/readiness`, `/actuator/health/liveness`) with `terminationGracePeriodSeconds: 35`.
4. `sftp-runtime` and `sftp-shared` use SFTPGo's lock-free `memory` provider (seeded from `loaddata.json`) with `SFTPGO_COMMON__MAX_PER_HOST_CONNECTIONS=200` to eliminate SQLite-on-NFS contention, and processed files are kept archived in UTC daily folders (`processed/YYYY-MM-DD/`).
5. **Scaling beyond single-node MiniPC (>1M files/day bursts):** Raise `maxReplicaCount` in `keda-scaledobject.yaml` across multi-node workers and consider decoupling SFTP ingestion via SFTPGo event hooks + object storage/message queue (NATS/RabbitMQ/Kafka).

---

## Code Structure & Extending the Runtime

### Package Overview (`be.pxl.services.runtime`)

| Package | Responsibility |
|---|---|
| `config` | SFTP connection pools (`RuntimeSftpConfig`, `SharedSftpConfig`), Java 21 virtual-thread worker executor, scheduler, and validated `@ConfigurationProperties` records |
| `domain` | Immutable pipeline records (`IncomingInterface` → `ClaimedInterface` → `ConvertedInterface`, `ActiveMappingPackage`, `ClaimReadResult`) |
| `poller` | Adaptive drain-loop scheduler (`InterfacePoller`), TTL candidate buffer (`CandidateBuffer`), per-file worker lifecycle (`InterfaceWorker`), and failure classification (`FailureReasons`) |
| `processor` | Pipeline orchestration (`MappingInterfaceProcessor`) and converted XML delivery (`SftpConvertedInterfaceDispatcher`) |
| `mapping` | Magic-byte detection (`FileTypeDetector`), `MPackage.json` parsing (`MappingPackageParser`), pluggable `InterfaceConverter`, `XmlConversionEngine`, repeating scope resolution (`RepeatingScopeResolver`, `ScopedSourceContext`), and expression/formula evaluators |
| `storage` | SFTP operations for `sftp-runtime` (`SftpRuntimeInterfaceStorage`, `SftpIncomingScanner`, `SftpStaleClaimRecovery`, `SftpDirectoryOperations`) and `sftp-shared` (`SftpMappingPackageStorage`, `SingleFlightTtlCache`), plus pooled session retry (`SftpSessionRetrySupport`) |
| `controller` | Read-only REST endpoint (`GET /packages/active`) |
| `exception` | Domain/storage exception hierarchy consumed by `FailureReasons` and `GlobalExceptionHandler` |
| `metrics` | Micrometer/Prometheus gauges, counters, and timers (`RuntimeMetrics`) |

### Adding a New Input Format (e.g. EDI or PDF)

Because the poller, SFTP storage, and processor are format-agnostic, adding a new incoming customer format only requires 4 steps:

1. **Detect the format (optional):** If the format has recognizable leading bytes/headers, add its signature to `FileTypeDetector` (or rely on explicit `meta.input_format` in `MPackage.json`).
2. **Implement `InterfaceConverter`:** Create a Spring `@Service` implementing `InterfaceConverter` (`format()`, `supports(...)`, and `convert(byte[], MappingPackageDefinition)` returning target H. Essers XML bytes). Spring automatically injects all `InterfaceConverter` beans into `MappingInterfaceProcessor`.
3. **Use the shared exception hierarchy:** Throw `InvalidInterfaceInputException` (or a subclass) for malformed customer input and `InterfaceConversionException` (or a subclass) for transformation errors so `FailureReasons` automatically classifies them as expected business rejections in `error/` without stack traces.
4. **Configure extensions (optional):** Keep `SFTP_RUNTIME_ALLOWED_EXTENSIONS` empty to accept all non-staging files via magic-byte detection, or add the new extension if restricting incoming filenames.

---

## Running & Testing Locally

```bash
# 1. Start local SFTPGo containers (from repository root)
docker compose -f Scripts/docker-compose.sftp.yml up -d

# 2. Load your local .env (never committed)
source .env

# 3. Run unit, embedded SSHD integration, and JaCoCo checks
cd Runtime
bash ./mvnw clean verify

# 4. Run the service locally
bash ./mvnw spring-boot:run
```
