# FileGrid PPC

**The single, secure entry point for every file Rețele Electrice România receives from the field** — smart-meter readings, substation fault records, customer connection documents and drone inspection videos. FileGrid decides per data category *where and how* each file is written (S3, FTP or database), proves that what comes back is byte-identical to what went in, and measures everything so the company can decide, with data, which storage fits which job.

```
./start.sh          # one command on a clean machine with Docker
```

---

## Contents

1. [Quick start](#1-quick-start)
2. [Architecture](#2-architecture)
3. [How each requirement is met](#3-how-each-requirement-is-met)
4. [Live demo playbook (for the jury)](#4-live-demo-playbook-for-the-jury)
5. [Data categories & guarantees](#5-data-categories--guarantees)
6. [Core engine](#6-core-engine)
7. [Security model](#7-security-model)
8. [Observability](#8-observability)
9. [Statistics & interpretation](#9-statistics--interpretation)
10. [API reference](#10-api-reference)
11. [Live demo & specification test suites](#11-live-demo--specification-test-suites)
12. [Development](#12-development)
13. [Design decisions & trade-offs](#13-design-decisions--trade-offs)
14. [Repository layout](#14-repository-layout)

---

## 1. Quick start

**Prerequisites:** Docker Engine 24+ (Docker Desktop on Windows/macOS; on Windows run from WSL2 or Git Bash). ~8 GB free RAM, ports 80/443 free (or set `HTTPS_PORT`/`HTTP_PORT`). Nothing else: `start.sh` downloads pinned, checksum-verified `k3d` (and `kubectl` if missing) into `./.bin`.

```bash
git clone <repo> && cd eestec_hackathon
./start.sh                       # build + deploy everything to a local Kubernetes cluster
```

`start.sh` will:

1. create `.env` from `.env.example`, filling **every secret with a fresh random value generated on your machine** (passwords, 256-bit AES master key, JWT key, device API key). `.env` is git-ignored — no secret ever lives in the repository;
2. create a one-node [k3d](https://k3d.io) cluster, build the five images and load them into it;
3. deploy the whole stack (API, gateway, UI, PostgreSQL ×2, MinIO, FTP, Prometheus, Grafana, simulator, Discord notifier) and wait until it is ready;
4. export the local CA as `./filegrid-ca.crt` and print the URLs and the generated logins: `admin`, plus two default accounts, **`denis`** (role FIELD, mobile upload) and **`lucas`** (role DISPATCH). Their random passwords are in `.env` (`DENIS_PASSWORD`, `LUCAS_PASSWORD`), never in the repository. The API creates them at startup only if they do not exist, so a password changed in the *Users* tab survives restarts.

| What | Where |
|---|---|
| Web UI | `https://localhost` (login printed by `start.sh`, also in `.env`) |
| Grafana | `https://localhost/grafana/` (admin / `GRAFANA_ADMIN_PASSWORD`) |
| API | `https://localhost/api/v1/...` |

The certificate is issued by a CA generated at first start. Accept the browser warning once, or import `filegrid-ca.crt` as a trusted authority.

```bash
./start.sh --status              # pods and autoscaler state
./start.sh --scale 3             # keep at least 3 API pods (autoscaling 3..6)
./start.sh --autoscale 2:5       # custom autoscaling range (default 1:6)
./scripts/smoke-test.sh          # quick end-to-end smoke check (≈30 s)
./scripts/security-test.sh       # live security, RBAC, JWT, PII & tamper audit suite
./scripts/speed-test.sh          # live concurrency, streaming throughput & S3/FTP/DB speed test
./scripts/validate-spec.sh       # full FileGrid PPC.pdf §2.1–§5 compliance validator
./start.sh --down                # DELETE the cluster and all data
HTTPS_PORT=8443 ./start.sh       # alternative ports on first run
```

### Autoscaling and load balancing (Kubernetes mode)

* The **API** (`filegrid-api`) is a Deployment behind a headless Service with a HorizontalPodAutoscaler: **1–6 pods**, scaling on CPU (60 % of the 500 m request) and memory (820 Mi per pod). It scales up by 2 pods per 30 s and down by 1 pod per 2 min after a 10-minute calm period, and pods get up to 330 s to finish in-flight transfers before they stop. The cap of 6 keeps the pools (40 + 24 connections per pod) inside the PostgreSQL connection limits.
* The **gateway** (nginx) resolves the API's pod IPs through cluster DNS and balances per request with `least_conn`; it autoscales 1–3, the UI 1–2.
* PostgreSQL ×2, MinIO, FTP, Prometheus and Grafana are single instances on persistent volumes. Only the stateless tier scales out. Chunked uploads are staged on a volume shared by all API pods (single-node cluster).
* Storage backends only accept traffic from the API (NetworkPolicy), like the internal networks in Compose.
* After a reboot or a Docker restart just run `./start.sh` again: it restarts the stopped cluster, keeps all data (about a minute) and rebuilds nothing that has not changed. `./start.sh --down` is the only command that deletes data.
* Locally the gateway sees the cluster load balancer's address instead of the real client IP (a Docker Desktop/k3d limitation), so audit logs and login throttling cannot tell clients apart there.

### The interface

Made to be easy for people who are not technical. Each role only sees what it needs:

| Role | Menu |
|---|---|
| Field crew (`denis`) | **Send a file** (a guided, big-button flow: what, where, how serious, choose the file) and **My Tasks** |
| Dispatcher (`lucas`) | **Files**, **My Tasks**, **Incidents** (alerts and dispatch tickets), **Grid insights** |
| Administrator (`admin`) | everything above, plus **Observability**, **Policies**, **Demo Tools**, **Users & Roles** |

Technical detail (pieces, hashes, storage names) stays behind a *Details* toggle. Incidents open in a side panel; files open in a drawer with the integrity proof, timeline and audit trail. On a phone the menu is the round button at the top right, and dispatchers get a floating *Trigger Alert* button. The API enforces the same permissions, whatever the menu shows.

### Tests

| Script | What it proves | Runs against |
|---|---|---|
| `scripts/smoke-test.sh` | ingestion, idempotency, resumable encrypted upload, tamper detection, policy change and failover, audit chain (≈1 min) | Kubernetes or Compose |
| `scripts/security-test.sh` | TLS, auth and RBAC, JWT, PII protection, **network isolation checked on the live stack** | Kubernetes or Compose |
| `scripts/validate-spec.sh` | the requirements of `FileGrid PPC.pdf`, section by section | Kubernetes or Compose |
| `scripts/speed-test.sh` | burst ingestion, throughput per storage, constant memory for large files | Kubernetes or Compose |
| `scripts/k8s-test.sh` | what only Kubernetes provides: per-request balancing across pods, pod kills and rolling restarts under traffic without errors, an upload surviving pod kills (shared staging), data surviving PostgreSQL/MinIO restarts, NetworkPolicy enforcement, autoscaling up under a storm (≈12 min; `--with-scale-down` also waits for the real scale-down, ≈25 min more; `--only=3,8` runs selected sections) | Kubernetes |

The scripts find the running stack themselves (`scripts/lib-runtime.sh`). If neither the cluster nor Compose is running they fail instead of passing: a check that cannot run is a failure. `k8s-test.sh` temporarily raises the autoscaler minimum to 3 pods and restores it when it exits.

### Docker Compose mode

The same stack still runs without Kubernetes (no autoscaling):

```bash
./start.sh --compose                  # build + start
./start.sh --compose --scale 3        # 3 fixed API replicas
./start.sh --compose --down           # stop (data kept)      --reset: stop + wipe volumes
```

Both modes use the same ports; stop one before starting the other. Once `.env` exists, plain `docker compose up --build -d [--scale filegrid-api=3]` works too.

---

## 2. Architecture

```mermaid
flowchart LR
  subgraph outside[Outside world]
    U[Dispatch / field teams<br/>browser]
    M[Smart meters &<br/>substation devices]
  end

  subgraph edge[edge-net · only published ports]
    GW[gateway · Nginx<br/>TLS 1.2/1.3 · HTTP→HTTPS<br/>least-conn LB, live DNS re-resolve]
  end

  subgraph app[app-net · internal]
    UI[filegrid-ui<br/>React + Tailwind]
    API1[filegrid-api #1]
    API2[filegrid-api #2]
    API3[filegrid-api #N]
    SIM[simulator<br/>meters + fault devices]
    PROM[Prometheus]
    GRAF[Grafana]
  end

  subgraph storage[storage-net · internal, reachable only by filegrid-api]
    PG[(postgres<br/>metadata · audit · policies<br/>idempotency ledger · analytics)]
    S3[(MinIO · S3)]
    FTP[(vsftpd · FTP)]
    BDB[(blobstore-db<br/>PostgreSQL Large Objects)]
  end

  U -- HTTPS --> GW
  M -. HTTPS + X-API-Key .-> GW
  SIM -- HTTPS + X-API-Key --> GW
  GW --> UI
  GW --> API1 & API2 & API3
  GW --> GRAF
  API1 & API2 & API3 --> PG & S3 & FTP & BDB
  API1 -. control .-> SIM
  PROM -- scrape /actuator/prometheus (DNS SD) --> API1 & API2 & API3
  GRAF --> PROM
```

**Write path** of any file (streamed end to end, constant memory):

```mermaid
sequenceDiagram
  participant C as Client
  participant G as Gateway (TLS)
  participant A as filegrid-api
  participant B as Category bulkhead
  participant P as Policy table
  participant S as Primary storage
  participant F as Fallback storage
  participant D as Metadata DB
  C->>G: upload (X-Trace-Id assigned)
  G->>A: proxied, streamed
  A->>B: submit to fault-/meter-/docs-/drone-executor
  B->>P: POLICY_RESOLVED (2 s cache, cluster-wide)
  B->>S: stream → SHA-256(original) → AES-256-GCM → SHA-256(stored)
  alt primary fails ×(maxRetries+1) or circuit open
    B->>F: FAILOVER: same stream to fallback
  end
  B->>D: METADATA_COMMITTED (hashes, real location, wrapped key) — one transaction
  A-->>C: 201 + file id + SHA-256 + trace id
```

| Service | Image | Role | Exposed |
|---|---|---|---|
| `gateway` | nginx 1.28 (custom) | TLS, HTTP→HTTPS, load balancing, upload streaming | **80, 443** |
| `filegrid-api` | Spring Boot 3.5 / Java 21 | stateless core; scale with `--scale` | no |
| `filegrid-ui` | React 19 + Vite + Tailwind 4, served by nginx | dashboard | no (via gateway) |
| `postgres` | postgres:16 | FileGrid metadata DB (not a storage backend) | no |
| `blobstore-db` | postgres:16 | **DB storage backend** (Large Objects) | no |
| `minio` | pgsty/minio (community MinIO build) | **S3 storage backend** | no |
| `ftp-server` | delfer/alpine-ftp-server (vsftpd) | **FTP storage backend** | no |
| `simulator` | python:3.12 (stdlib only) | smart meters + fault devices, NORMAL / STORM 10x | no |
| `prometheus`, `grafana` | v3.5 / 12.1 | metrics, provisioned dashboard + alert rules | Grafana via gateway |

---

## 3. How each requirement is met

| Requirement (brief) | Implementation | Shown live via |
|---|---|---|
| Store/retrieve all 4 categories | Unified ingest pipeline; resumable chunked uploads (UI) + multipart + meter endpoint | Files tab |
| FTP, S3 and DB each used, each a separate service | `S3StorageAdapter` (AWS SDK v2 multipart), `FtpStorageAdapter` (Commons Net), `DbStorageAdapter` (PostgreSQL Large Objects on its own instance) — seed policy uses all three | Policies tab, file storage column |
| Policy per category configurable without code | `routing_policies` table seeded from `config/routing-policies.yml`, edited live (`PUT /api/v1/policies/{category}`, UI), versioned + audited | Policies tab |
| Retrieved file identical, and provable | SHA-256 of original + stored bytes captured while streaming; *Verify integrity* re-reads and recomputes; downloads verified before the last block is released | Verify button, proof panel |
| One-command startup on a clean machine | `./start.sh` (random secrets, build, health wait) | — |
| Users upload, search, download | Files tab: drag & drop, filters (category/storage/region/status/free text incl. SHA-256 & trace id) | Files tab |
| Meter simulator, configurable volume | `simulator/` — NORMAL 5/s, STORM 10x = 50/s, fault-record storms, duplicate replay | Demo & Chaos tab |
| **10x spike in one category doesn't degrade others** | per-category bulkhead executors (`fault-executor`, …) + shared-nothing queues; analytics compare other categories' p95 during storms | Observability (bulkheads), Business tab §2 |
| **Capacity grows by adding instances** | stateless API, shared staging volume, DB-backed state; Kubernetes HPA adds API pods under load (1–6), DNS-resolved upstream in nginx, pod discovery in Prometheus | `./start.sh --status` during a storm, `./start.sh --scale 3`, "served by" in header |
| **1 GB+ without proportional resources** | pure streaming everywhere: 8 MB S3 part buffer, 256 KB LO slices, 64 KB GCM segments, 5 MB chunks on disk | upload 512 MB, Grafana *JVM heap* panel stays flat |
| p50/p95/p99, throughput, error rate per category & storage | Micrometer histogram `filegrid_operation_duration_seconds{category,storage,operation,status}` + DB operation log | Observability tab, Grafana |
| Trace one operation request → storage | `X-Trace-Id` filter, MDC in JSON logs, persisted spans | Trace explorer, file timeline |
| Automatic notification when a guarantee is at risk | alert evaluator (cluster-elected) + immediate alerts; UI banner, JSON logs, optional webhook, Prometheus rules | banner at the top |
| Storages unreachable from outside | only the gateway Service is a LoadBalancer; a NetworkPolicy lets only the API reach the storage pods (Compose: `internal: true` networks) | `kubectl --context k3d-filegrid -n filegrid get svc`, `./scripts/security-test.sh` |
| Encrypted external traffic, authenticated access | TLS at gateway (HSTS); JWT for users, API keys for devices, 2-min download tickets | login |
| Breached storage doesn't expose PII | AES-256-GCM in FileGrid **before** any backend; per-file keys wrapped by a master key that never touches storage | tamper/download in a storage container shows ciphertext only |
| No passwords/keys in repo | `.env` generated locally, git-ignored | `git grep` |
| Storage failure doesn't stop other categories / lose confirmed files | per-backend circuit breaker, policy fallback, separate blobstore-db, real location stored per file | Chaos: outage toggle / `kubectl --context k3d-filegrid -n filegrid scale statefulset/minio --replicas=0` |
| Lossy/slow links: transfers complete or resume without intervention | chunk retries with backoff, server-side acknowledged-chunk list, resume after reload | "Unstable link" toggle, "Drop link" button |
| Retries don't duplicate readings; corruption detected at retrieval | idempotency ledger + UNIQUE constraints; integrity check on every download | duplicate batch; tamper test |

### Measured on the running stack

Docker 29 on Ubuntu 26.04 (WSL2), 12 vCPU and 8 GB RAM, after a clean `./start.sh`. `./scripts/smoke-test.sh` → **22/22 passed**.

| Check | Result |
|---|---|
| Benchmark, small 10 KB (p50 write) | **DB 2.0 ms** · S3 7.9 ms · FTP 38.7 ms |
| Benchmark, medium 2 MB (p95 write) | S3 25.8 ms · DB 47.4 ms · FTP 248.7 ms |
| Benchmark, large 64 MB (write throughput) | **FTP 367 MB/s** · S3 164 MB/s · DB 77 MB/s |
| Storm 10x (meters) | 49.7 readings/s acknowledged (11.1× normal), 0 % errors, 0 rejected, client p95 17 ms; fault/docs executors untouched |
| 300 MB drone video | 60 resumable chunks → FTP, SHA-256 identical, download byte-identical; API container memory **393–436 MiB** throughout (while the benchmark and storm also ran) |
| Real outage (`docker compose stop minio`; on Kubernetes `kubectl ... scale statefulset/minio --replicas=0`) | S3 DOWN detected in ~6 s + CRITICAL alert; fault uploads failed over to DB in 56 ms; FTP files still downloadable; meters kept 50/s; after restart the alert auto-resolved and writes returned to S3 |
| API restart during traffic | simulator saw 75 × HTTP 502 from the gateway, retried every one: **0 readings lost**, 0 duplicated |
| Duplicate replay (50 acknowledged readings) | 50 recognised, **0 stored**, 0 duplicate rows in the DB |
| `--scale filegrid-api=3` | 3 healthy replicas, requests spread 13/11/6 by the gateway, all 3 auto-discovered by Prometheus |

---

## 4. Live demo playbook (for the jury)

Open the UI (`https://localhost`) and Grafana (`/grafana/`) side by side. Each step takes about 1 minute.

1. **Single command & security.** Show `./start.sh` output; `kubectl --context k3d-filegrid -n filegrid get svc` → only `gateway` is a LoadBalancer (Compose mode: `docker compose ps`). `curl -k https://localhost/api/v1/files` → `401`. `git grep -i password -- ':!*.md'` → nothing secret.
2. **Meters stream in (NORMAL).** *Demo & Chaos* → simulator is in **Normal · 5/s**. The ledger card counts stored readings, and *Observability* shows METER_READINGS throughput and latency.
3. **Zero duplication.** Click **Send duplicate batch (50)** → `ZERO DUPLICATION`: 50 recognised, **0 newly stored**, *duplicate rows persisted = 0*.
4. **Upload all categories.** *Files* → test buttons: **Fault 4 MB**, **PII doc 2 MB**, **Drone 512 MB**. Each lands on the storage its policy dictates; the doc shows the 🔒 *encrypted* badge.
5. **Unstable field link.** Turn on **Unstable field link** (30% of chunk transfers killed) and click **Drop link** on the drone upload. It reports *Connection lost — auto-resuming*, retries failed chunks and completes **without intervention**. Reload the page and re-add the same file: it resumes from the server's acknowledged chunks.
6. **Constant memory.** While the 512 MB video uploads, Grafana → *JVM heap used per instance* stays flat.
7. **Integrity proof.** Open a file → **Verify integrity**. The proof panel shows the upload-time SHA-256, the recomputed SHA-256 and `match`.
8. **Tamper detection.** *Demo & Chaos → Tamper test*: pick a file → **1 · Flip a byte in storage** → **2 · Verify** shows `INTEGRITY FAILURE` with expected/actual hashes (for encrypted files: the failed AES-GCM segment and its byte range). A critical alert appears in the banner, and **3 · Try to download** is refused. For full credibility, tamper outside FileGrid: `./scripts/tamper-in-storage.sh FTP <storageKey>`.
9. **Policy change, no code.** *Policies* → set DRONE_VIDEOS primary to **S3** → *Apply policy*. The next upload goes to S3, and *Change history* shows the versioned change.
10. **Storage outage & failover.** *Demo & Chaos* → toggle **Outage** on S3 (or really: `kubectl --context k3d-filegrid -n filegrid scale statefulset/minio --replicas=0`, and `--replicas=1` to bring it back; Compose mode: `docker compose stop minio`). The header turns red and a `STORAGE_DOWN` alert fires. New fault/doc uploads land on their fallback, marked *failover*. Meters (on DB) never stop, and files already on FTP/DB still download. Turn it back on; the alert resolves.
11. **Storm 10x.** Switch meters to **Storm 10× · 50/s** (optionally fault records to **Storm**). In *Observability → Bulkheads*, only the stormed executor fills. FAULT_RECORDS p95 stays flat, and no meter errors fire.
12. **Trace one operation.** Click any file → *timeline* (or paste an `X-Trace-Id` in *Trace explorer*): RECEIVED → QUEUED → POLICY_RESOLVED → ENCRYPTING → STORAGE_WRITE (→ FAILOVER) → METADATA_COMMITTED, with the replica that served it.
13. **Scale out.** Start a storm (step 11) and watch `./start.sh --status`: the autoscaler adds API pods (about 30 s per step of two, up to 6). Or force it with `./start.sh --scale 3`. The *served by* label in the header changes between polls, and Grafana *Requests/s per API instance* shows one line per pod. After the storm the API shrinks back one pod at a time, once the load has been calm for 10 minutes.
14. **Decisions from data.** *Demo & Chaos* → **Run benchmark**, then the *Business & Grid* tab:
    - §1 recommends a storage per category, with measured evidence, the reasoning, and *Apply in one click*;
    - §2 compares the normal day with the storm (load factor, p95 deltas, isolation verdict);
    - §3 shows grid insights: Dobrogea voltage sags vs EN 50160, Muntenia consumption spikes, fault hotspots, and the meters to inspect first.

---

## 5. Data categories & guarantees

| Category | Ingress | Guarantee | How |
|---|---|---|---|
| `METER_READINGS` (1–50 KB JSON) | simulator → `POST /api/v1/meter-readings` (API key) | zero loss, zero duplication | key = `X-Idempotency-Key` or `SHA-256(meterId\|timestamp)`; **claim** (`INSERT … ON CONFLICT DO NOTHING`) → store → **commit** metadata + analytics row + ledger in one transaction; duplicates return the original receipt (`200, duplicate=true`); failed stores release the claim (meter retries, nothing lost); `UNIQUE(idempotency_key)` and `UNIQUE(meter_id, reading_ts)` as backstops. The simulator keeps every unacknowledged reading in a retry queue. |
| `FAULT_RECORDS` (1–10 MB) | UI / devices | available to dispatch immediately | dedicated `fault-executor` bulkhead; synchronous completion (≤ 20 s window) returns the stored file; p95 > 2 s alert |
| `CONNECTION_DOCS` (0.1–10 MB, PII) | UI | protected even if storage is breached; auditable | AES-256-GCM envelope encryption inside FileGrid (cannot be disabled — enforced in API **and** DB `CHECK`); every UPLOAD / DOWNLOAD / VERIFY / TAMPER / POLICY_CHANGE / LOGIN in an append-only, hash-chained `audit_logs` table |
| `DRONE_VIDEOS` (100 MB – 1 GB+) | UI | survives slow/unstable links; constant memory | 5 MB resumable chunks (`init` / `PATCH chunk?index=N` with `X-Chunk-Sha256` / `complete`), staged on a volume shared by all replicas, assembled as a lazy `SequenceInputStream` on `drone-executor` |

---

## 6. Core engine

**Storage abstraction** — `StorageEngine { storeStream, retrieveStream, delete, healthCheck, tamper }`. Every call goes through `StorageGateway`, which applies chaos switches, a per-backend **circuit breaker** (3 consecutive failures → open 10 s, so storms fail over instantly instead of paying timeouts), and metrics.

| Adapter | Streaming strategy |
|---|---|
| S3 (MinIO) | single PUT for small objects; multipart with one reusable 8 MB part buffer otherwise; aborted on failure; SDK retries disabled (FileGrid's router owns retries) |
| FTP | binary passive mode; NAT-safe data connections; upload to `key.part-xxxx` then atomic rename; concurrency capped to the passive port range |
| DB | PostgreSQL Large Objects via `LargeObjectManager`, 256 KB `lo_read/lo_write` slices — never a 1 GB `BYTEA` in the JVM; native in-place tamper via `lo_lseek` |

**Dynamic routing & failover** — policy = `{primaryStorage, fallbackStorage, encryptionRequired, maxRetries}`. A write tries the primary `1 + maxRetries` times with exponential backoff (skipped immediately if its circuit is open or it is chaos-disabled), then the fallback. Each attempt re-streams from a replayable source with a **fresh data key**. The real location is stored in `files_metadata.storage_backend` (`intended_storage` keeps the policy's choice). A failover event is persisted, counted (`filegrid_failover_total`) and alerted.

**Integrity** — while streaming: `DigestInputStream` before encryption → `original_sha256`, after encryption → `stored_sha256`. Verification re-reads the stored bytes, recomputes `stored_sha256` and, for encrypted files, authenticates every GCM segment and recomputes `original_sha256`. On mismatch the file is marked `CORRUPTED` (quarantined), a CRITICAL alert fires, and the proof (expected vs actual hash, sizes, failed segment and byte range) is stored. Downloads ≤ 64 MB are verified completely **before** the first byte is sent. Larger downloads are verified while streaming and the final 64 KB block is held back until the hash matches, so a corrupted file never arrives complete.

**Encryption format (FGE1)** — segmented AES-256-GCM, in the style of Tink's streaming AEAD:

- 64 KB segments, each with its own tag;
- nonce = 7-byte random prefix ‖ segment counter ‖ last-segment flag, so reordering and truncation are detected;
- AAD = header ‖ file id, so ciphertext can't be swapped between files.

A single GCM pass over 1 GB cannot be decrypted in constant memory (the JDK buffers until the tag), so segmentation is what makes encrypted 1 GB files streamable. Per-file data keys are wrapped with the master key (AES-GCM, AAD = file id) and stored only in the metadata DB.

**Bulkheads** — one bounded `ThreadPoolExecutor` + queue per category (`meter-executor` 16/400, `fault-executor` 8/200, `docs-executor` 6/100, `drone-executor` 3/50; configurable). Controllers return `CompletableFuture`, so Tomcat threads are released. A full queue sheds load with `429 + Retry-After` *for that category only*. Meters retry idempotently.

---

## 7. Security model

- **Network**: storages, the metadata DB, Prometheus and the simulator are on Docker networks marked `internal: true` — no route from outside. Only the gateway publishes ports. `/actuator` is never proxied.
- **Transport**: TLS 1.2/1.3 at the gateway, HSTS, HTTP → HTTPS redirect. The CA and server certificate are generated at first start (the CA key is deleted after signing). The simulator verifies the gateway against that CA.
- **Authentication**: users log in for an 8 h HS256 JWT (login rate-limited at nginx and in the API). Devices use an `X-API-Key` → role `INGEST`, which can only post meter readings and fault records. Browser downloads use a 2-minute JWT scoped to one file id, accepted as a query parameter only on `/files/{id}/content`.
- **Data at rest**: PII is encrypted before leaving FileGrid. A storage dump yields only FGE1 ciphertext, and the keys live in another database, wrapped by a master key that exists only in the API's environment.
- **Audit**: append-only (triggers reject UPDATE/DELETE/TRUNCATE) and SHA-256 hash-chained. `GET /api/v1/audit/verify-chain` recomputes the chain and pinpoints the first altered or deleted entry.
- **Secrets**: none in Git. `start.sh` generates them, and containers receive them via environment from the git-ignored `.env`.

---

## 8. Observability

- **Tracing** — `X-Trace-Id` accepted or generated per request, returned in every response, put in MDC (structured JSON logs via Spring Boot's logstash format) and propagated to bulkhead threads. Each step is logged with its duration and persisted (batched) to `trace_spans`, so any replica can render the timeline.
- **Metrics** (`/actuator/prometheus`, scraped by DNS service discovery across all replicas):

  | Metric | Labels / notes |
  |---|---|
  | `filegrid_operation_duration_seconds` | `category, storage, operation=ingest\|write\|read\|verify\|delete, status`; 17 SLO buckets from 1 ms to 300 s |
  | `filegrid_operation_bytes_total` | |
  | `filegrid_storage_up` | |
  | `filegrid_failover_total` | |
  | `filegrid_meter_duplicates_total` | |
  | `filegrid_integrity_failures_total` | |
  | `filegrid_bulkhead_active`, `filegrid_bulkhead_queue_depth`, `filegrid_bulkhead_rejected_total` | |
  | JVM / HTTP | standard Micrometer metrics |
- **Grafana** — provisioned datasource + dashboard *FileGrid PPC — Operations*:
  - health, ingest rate, error rate, duplicates, failovers, integrity failures;
  - p50/p95/p99 per category and per storage (write and read);
  - throughput in files/s and bytes/s;
  - error rates;
  - bulkheads;
  - requests per replica;
  - JVM heap.
- **Business alerts** — raised in PostgreSQL with cross-replica deduplication; shown in the UI banner, logged as structured ERROR/WARN, and POSTed to `ALERT_WEBHOOK_URL` (Slack-compatible) if set:

  | Rule | Fires when |
  |---|---|
  | `STORAGE_DOWN` | health probe every 5 s fails |
  | `METER_ERRORS` | any failed meter ingest in the last 60 s |
  | `METER_DUPLICATES` | more than 30 duplicates/min |
  | `FAULT_LATENCY` | FAULT_RECORDS p95 > 2 s over 5 min |
  | `INTEGRITY_FAILURE` | any failed verification |
  | `FAILOVER` | primary storage rejects writes (auto-resolves) |
  | `METER_INGEST_STOPPED` | readings were flowing, then none stored for 60 s in any region (skipped while the simulator is OFF) |
  | `DISK_SPACE_LOW` | < 15 % free (CRITICAL < 5 %) on the Docker disk holding staging + storage volumes |
  | `SERVICE_DOWN` | a container fails 3 health probes in a row. Raised by the Discord notifier's own watchdog, so it still works when the API is down; not shown in the UI |
  | `MANUAL_DISPATCH` | raised by an operator from the UI |

  **Grid alerts** (`GRID_*`, for dispatch) come from the uploaded data itself. They are evaluated every minute per region, on one elected replica (`GridAlertEvaluator`). Each one compares the last 5 min with that region's own baseline (absolute share **and** ≥ 3× the usual share), so a region that is always slightly noisy doesn't alert all the time:

  | Rule | Fires when |
  |---|---|
  | `GRID_VOLTAGE` | ≥ 5 % of readings outside EN 50160 (< 207 V / > 253 V); CRITICAL ≥ 15 % |
  | `GRID_OVERCURRENT` | ≥ 2 % of readings with a phase current > 40 A (peak over the reading's samples); CRITICAL ≥ 10 % |
  | `GRID_CONSUMPTION_SPIKE` | ≥ 5 % of readings above the region's μ+3σ kWh (24 h), independent of meter flags |
  | `GRID_TAMPER` | a meter reports `TAMPER_DETECTED` ≥ 2× within an hour (CRITICAL for ≥ 5 meters) |
  | `GRID_READINGS_LOW` | a region sends < 40 % of its usual readings (CRITICAL < 15 %) while other regions are normal: possible outage / comms loss there |
  | `GRID_READINGS_HIGH` | a region sends > 3× its usual readings (storm, mass retries) |
  | `GRID_FAULT_CLUSTER` | ≥ max(5, 3× usual) HIGH/CRITICAL fault records from one region in 15 min |

  **Demo:** make one region's data anomalous for a while (admin, audited). For example:
  ```bash
  curl -sk -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
    -d '{"region":"Dobrogea","type":"VOLTAGE_SAG","durationSeconds":300}' https://localhost/api/v1/simulator/grid-event
  ```
  Types: `VOLTAGE_SAG`, `OVERCURRENT`, `CONSUMPTION_SPIKE`, `SILENCE` (the region's meters stop reporting) and `CLEAR`. The alert fires within about 1–2 minutes.

  Prometheus carries equivalent rules in `observability/prometheus/alerts.yml` for the original platform rules.

### Discord alerts (`discord-notifier`)

A small send-only bot (`discord-notifier/`, Python + discord.py) pushes every alert to Discord the moment it is raised, and again when it resolves. FileGrid POSTs each event to the container over the internal `app-net`, authenticated with the generated `ALERT_NOTIFIER_TOKEN`. The container reaches Discord through `egress-net` and publishes no ports.

| Channel | Who can see it | Receives |
|---|---|---|
| `#admin-alerts` | role **Admin** | the state of the **platform**: `STORAGE_DOWN`, `DISK_SPACE_LOW`, `SERVICE_DOWN`, `METER_INGEST_STOPPED`, `METER_ERRORS`, `FAULT_LATENCY`, `FAILOVER`, `INTEGRITY_FAILURE`, … |
| `#dispatch-alerts` | role **Dispatch** | what the **data** says about the grid: every `GRID_*` rule + `MANUAL_DISPATCH` |
| none | role **Field** | no alerts |

**Pings:** the channel's role is mentioned for CRITICAL alerts and for every `MANUAL_DISPATCH`. WARNING/INFO alerts and all "resolved" messages are posted silently. Add rules to dispatch with `DISCORD_DISPATCH_RULES`; `GRID_*` rules always go there.

**Watchdog:** every 15 s the notifier probes `filegrid-api`, `gateway`, `filegrid-ui`, `simulator`, `prometheus` and `grafana` on `app-net`. After 3 consecutive failures it posts `SERVICE_DOWN` to `#admin-alerts`, and it posts again when the service recovers. It does this itself, so it still works when the API is down. Nothing alerts during the first 3 minutes after start-up unless a service has already been seen healthy. Override the probe list with `NOTIFIER_PROBES="name=url,…"`, or set it to `none`.

**Setup:**
1. Create the roles and the two private channels. In each channel, deny `@everyone` View Channel and allow the matching role.
2. Create the bot in the Discord Developer Portal. Set Installation → Install Link to *None*, then turn Public Bot off. Invite the bot with OAuth2 → URL Generator: scope `bot`, permissions View Channels, Send Messages, Embed Links, Read Message History, Mention Everyone.
3. Fill the `DISCORD_*` keys in `.env`:
   - `DISCORD_BOT_TOKEN`;
   - the server ID;
   - both channel IDs;
   - both role IDs.

   Then run `./start.sh`.

On startup the bot logs a check of the setup. It warns if a channel is visible to `@everyone`, if a role can't see its channel, or if the bot lacks permissions. `GET /healthz` inside the container shows the connection state, the sent/failed counters and the watchdog status. With the `DISCORD_*` keys empty, the bot runs in a disabled mode that accepts and discards alerts, so the stack works without Discord. Run the routing unit tests with `python -m unittest discover -s discord-notifier`.

---

## 9. Statistics & interpretation

`GET /api/v1/analytics/summary` (UI tab *Business & Grid*) answers the brief's three questions with numbers *and* sentences a decision-maker can act on:

1. **Which storage fits which category, and why?** It builds a matrix per storage × size class (SMALL < 64 KB, MEDIUM < 16 MB, LARGE) from live traffic and benchmarks: p50/p95/p99, MB/s, ms per MB and error rate. Each category is scored on what matters for it:
   - meters: p95 small writes;
   - faults and docs: p95 write + read;
   - drone video: sustained MB/s.

   Errors are penalised. The output is a ranked recommendation with the measured evidence, the architectural reasoning (e.g. DB large objects bloat backups; FTP pays per-session setup on small files; S3 pays per-request overhead) and a one-click *Apply* to the live policy.
2. **Storm day vs normal day.** Every operation is tagged with the active simulator regime. The comparison covers per-category rate, p50/p95/p99, error rate, duplicates blocked and failovers. It also reports whether the *non-stormed* categories degraded, which is the isolation proof.
3. **What the data says about the grid.** Per region:
   - energy share and hourly load profile;
   - anomaly rate vs network average, with the dominant cause;
   - EN 50160 voltage violations (< 207 V / > 253 V);
   - statistical consumption spikes (> μ+3σ, independent of meter flags; fraud/tamper candidates);
   - fault hotspots by severity, with a correlation note when the same region leads in both voltage sags and faults;
   - the meters to inspect first.

---

## 10. API reference

All under `https://localhost/api/v1`, `Authorization: Bearer <jwt>` unless noted. Errors are RFC 7807 JSON with `code` and `traceId`.

| Method & path | Purpose |
|---|---|
| `POST /auth/login` (public) | `{username,password}` → `{token, expiresAt}` |
| `GET /health` (public) | liveness through the gateway |
| `POST /meter-readings` (API key) | one reading (JSON); `X-Idempotency-Key` optional; 201 / 200 duplicate / 409 in-flight / 429 / 503 |
| `GET /meter-readings/integrity` · `/recent` | zero-loss/zero-duplication proof · latest readings |
| `POST /files` (multipart; API key for FAULT_RECORDS) | single-shot upload ≤ 100 MB (`file, category, region, severity, description, reference`) |
| `POST /uploads/init` · `PATCH /uploads/{id}/chunk?index=N` · `GET /uploads/{id}` · `POST /uploads/{id}/complete` · `DELETE /uploads/{id}` | resumable uploads |
| `GET /files?category&storage&region&status&q&page&size` · `GET /files/{id}` · `GET /files/stats` | search & metadata |
| `GET /files/{id}/verify` | integrity proof |
| `POST /files/{id}/download-ticket` → `GET /files/{id}/content` | verified streaming download |
| `GET /files/{id}/audit` · `GET /audit` · `GET /audit/verify-chain` | audit trail |
| `GET /policies` · `PUT /policies/{category}` · `GET /policies/history` | live routing policies |
| `GET /storage/health` · `GET /metrics/overview` · `/metrics/summary` · `/metrics/timeseries` | health & stats |
| `GET /traces/{traceId}` · `GET /traces?q=` | trace timelines |
| `GET /alerts?active=` · `POST /alerts/{id}/ack` · `/resolve` | business alerts |
| `GET /analytics/summary` | storage suitability, storm vs normal, grid insights |
| `GET /simulator/status` · `PUT /simulator/mode` · `POST /simulator/duplicates` | simulator control |
| `POST /benchmark/run` · `GET /benchmark/latest` · `GET /benchmark/{id}` | storage benchmark |
| `PUT /chaos/storage/{S3\|FTP\|DB}` · `POST /chaos/tamper/{fileId}` | chaos controls |

```bash
source .env; B=https://localhost; T=$(curl -sk -H 'Content-Type: application/json' \
  -d "{\"username\":\"$FILEGRID_ADMIN_USER\",\"password\":\"$FILEGRID_ADMIN_PASSWORD\"}" $B/api/v1/auth/login | sed 's/.*"token":"\([^"]*\)".*/\1/')
curl -sk -H "X-API-Key: $FILEGRID_API_KEY" -F category=FAULT_RECORDS -F region=Dobrogea -F severity=HIGH -F file=@trip.dat $B/api/v1/files
curl -sk -H "Authorization: Bearer $T" $B/api/v1/files/<id>/verify
```

---

## 11. Live demo & specification test suites

Four automated shell test suites in `scripts/` verify the running stack end-to-end through the HTTPS gateway (`https://localhost`). Run any of them after `./start.sh`:

```bash
./scripts/smoke-test.sh          # fast end-to-end sanity check (~30 s)
./scripts/security-test.sh       # comprehensive security, RBAC, encryption & tamper suite
./scripts/speed-test.sh          # throughput, latency percentiles (p50/p95/p99) & storage benchmark
./scripts/validate-spec.sh       # complete FileGrid PPC.pdf (§2.1, §3, §4, §5) compliance matrix
```

### 11.1 Security Test Suite (`./scripts/security-test.sh`)

Validates every security requirement from **Section 4 (Security)** and **Section 7** of the architecture:

| Step | What it tests | Expected result |
|---|---|---|
| **1. Transport & Gateway** | Plain HTTP (`:80`) redirect to HTTPS (`:443`), `Strict-Transport-Security` (HSTS), `X-Content-Type-Options: nosniff`, and end-to-end `X-Trace-Id` correlation propagation. | `301`/`308` redirect; security & trace headers present. |
| **2. Authentication & JWT Integrity** | Unauthenticated calls to protected endpoints, bad login passwords, valid HS256 JWT issuance, forged middle-segment JWT payload (`{"sub":"attacker","roles":["ADMIN"]}`), and corrupted signature bytes. | All unauthenticated/forged requests rejected with `401 Unauthorized`. |
| **3. Device `X-API-Key` Scoping** | Verifies smart-meter/field device key (`INGEST` role) can submit `METER_READINGS` and `FAULT_RECORDS`, but cannot upload `CONNECTION_DOCS` (PII) or read/modify `/files`, `/policies`, `/users`, `/alerts`, or `/audit`. | `201` on readings; `401` on invalid key; `403 Forbidden` on PII & admin/dispatch APIs. |
| **4. Role-Based Access Control (RBAC)** | Automatically provisions ephemeral `FIELD` and `DISPATCH` users (cleaned up on exit) and verifies strict privilege separation: `FIELD` can upload faults/drone videos but is blocked (`403`) from `CONNECTION_DOCS`, alerts, analytics, and admin APIs; `DISPATCH` can upload `CONNECTION_DOCS`, manage/assign/resolve business alert tickets, and view Grid Intelligence, but is blocked (`403`) from policies, users, simulator, and chaos controls; disabling an account immediately blocks login (`401`). | Every role boundary enforced with `200`/`201` vs. `403`/`401`. |
| **5. Download Ticket Scoping** | Requests a 2-minute single-file download ticket (`?access_token=`) and tests replaying it on `/api/v1/policies`, as a `Bearer` header on `/api/v1/files`, and on a different file's `/content` URL. | `200 OK` only on the target file's `/content`; `401`/`403` everywhere else. |
| **6. PII Encryption at Rest & Policy Guardrails** | Uploads a `CONNECTION_DOCS` file with personal data (CNP/name/address), verifies `encrypted=true` and `originalSha256 != storedSha256`, and attempts `PUT /api/v1/policies/CONNECTION_DOCS` with `{"encryptionRequired":false}` and identical primary/fallback backends. | Stored encrypted with AES-256-GCM; policy downgrade rejected with `400 PII_REQUIRES_ENCRYPTION`. |
| **7. Tamper Detection, Quarantine & Audit Chain** | Flips a byte directly in storage (`POST /api/v1/chaos/tamper/{id}`), runs `/verify`, attempts to download the tampered file, and runs `/api/v1/audit/verify-chain`. | `/verify` returns `valid=false` (`CORRUPTED`); download refused with `409 Conflict`; audit SHA-256 hash chain verified intact. |
| **8. Network Isolation & Secret Hygiene** | Checks that `.env` is untracked by Git (`git ls-files .env`) and verifies that `postgres`, `blobstore-db`, `minio`, `ftp-server`, and `simulator` publish zero host ports. | Zero tracked secrets; zero exposed internal storage ports. |

---

### 11.2 Speed, Throughput & Latency Suite (`./scripts/speed-test.sh`)

Measures live ingestion concurrency, deduplication speed, single-stream and chunked throughput (MB/s), and cross-storage latencies (`S3` vs `FTP` vs `DB`):

```bash
# Default run (120 concurrent meter readings @ 16 workers, 4 MB fault, 4 MB encrypted doc, 24 MB chunked drone video)
./scripts/speed-test.sh

# High-stress run (500 meter readings @ 32 workers, 100 MB drone video)
METER_COUNT=500 CONCURRENCY=32 DRONE_MB=100 ./scripts/speed-test.sh
```

| Step | What it measures | Configurable env vars |
|---|---|---|
| **1. High-Concurrency Smart Meter Burst** | Fires `METER_COUNT` concurrent smart-meter readings across `CONCURRENCY` parallel workers; reports wall-clock time, throughput (`readings/s`), client-side `p50` / `p95` / `p99` latency (ms), and verifies 0 dropped readings. | `METER_COUNT` (default `120`), `CONCURRENCY` (default `16`) |
| **2. Idempotent Duplicate Replay Speed** | Re-sends a batch of already-committed readings concurrently; measures deduplication fast-path throughput (`req/s`, `p50`/`p95` ms) and proves `duplicateReadingsPersisted = 0`. | Uses `CONCURRENCY` |
| **3. `FAULT_RECORDS` Synchronous Speed** | Uploads and downloads a medium COMTRADE payload (`1–10 MB` spec range), reporting write latency/throughput (MB/s), read latency/throughput (MB/s), and SHA-256 match. | `FAULT_MB` (default `4`) |
| **4. `CONNECTION_DOCS` AES-256-GCM Cipher Speed** | Uploads and downloads a connection document encrypted on the fly with streaming AES-256-GCM (`FGE1`), measuring encrypt+write and decrypt+read MB/s. | `DOC_MB` (default `4`) |
| **5. `DRONE_VIDEOS` Resumable Chunked Streaming** | Splits a large video file into chunks, streams each chunk with `X-Chunk-Sha256` verification, assembles in constant heap memory, and streams back down; reports end-to-end write & read MB/s. | `DRONE_MB` (default `24`; set `100`+ for heavy demo) |
| **6. Multi-Backend Storage Matrix (`S3` vs `FTP` vs `DB`)** | Triggers `/api/v1/benchmark/run` across `SMALL`, `MEDIUM`, and `LARGE` payloads on all 3 storage backends and prints a formatted comparison table of `Write p95`, `Read p95`, `Write MB/s`, and `Read MB/s`. | `RUN_BENCHMARK` (`1` default, `0` to skip) |

---

### 11.3 Full Specification Compliance Validator (`./scripts/validate-spec.sh`)

Walks through `FileGrid PPC.pdf` section by section and prints a `[PASS]` / `[FAIL]` scorecard mapped directly to the specification:

- **Section 2.1 — Data Categories & Critical Business Guarantees**:
  - `2.1.1 Citiri contoare (METER_READINGS)`: 1–50 KB automated ingest, `201 Created` on first send, `200 OK` (`duplicate=true`, same `fileId`) on retry, and `duplicateReadingsPersisted = 0` in `/api/v1/meter-readings/integrity`.
  - `2.1.2 Înregistrări de avarie (FAULT_RECORDS)`: 1–10 MB synchronous upload & immediate byte-identical dispatch download.
  - `2.1.3 Documente de racordare (CONNECTION_DOCS)`: 0.1–10 MB mandatory AES-256-GCM encryption at rest (`originalSha256 != storedSha256`), transparent decryption on download, and per-file `UPLOAD` + `DOWNLOAD` audit log entries.
  - `2.1.4 Video-uri inspecții dronă (DRONE_VIDEOS)`: Resumable chunked upload (`/uploads/init`, `PATCH /chunk`), rejection of corrupted chunks (`422 CHUNK_CHECKSUM_MISMATCH`), session resume state (`receivedChunks`), `/complete`, and byte-identical retrieval.
- **Section 3 — Minimum Functional Requirements**:
  - Verifies all 3 storage backends (`S3`, `FTP`, `DB`) are healthy and independent; switches routing policy live (`PUT /api/v1/policies/FAULT_RECORDS`) across `FTP`, `DB`, and `S3` without code changes or restarts; checks `./start.sh`, Web UI (`/`), and Smart Meter Simulator (`/api/v1/simulator/status`).
- **Section 4 — Non-Functional Requirements**:
  - **Scalability**: Verifies dedicated bulkheads for all 4 categories and Prometheus metrics (`/actuator/prometheus`).
  - **Observability**: Verifies `p50`/`p95`/`p99` latency metrics (`/api/v1/metrics/summary`), distributed `X-Trace-Id` spans (`/api/v1/traces/{traceId}`), and Dispatch business alert creation, assessment, user/group assignment, and ticket resolution (`/api/v1/alerts/{id}/assign`).
  - **Resilience**: Simulates an `FTP` outage (`PUT /api/v1/chaos/storage/FTP {"down":true}`), proves automatic failover to `DB` (`failover=true`), simulates storage corruption (`POST /api/v1/chaos/tamper/{id}`), and proves detection (`valid=false`) and quarantine (`409 Conflict` on download).
- **Section 5 — Statistics & Data Interpretation (`/api/v1/analytics/summary`)**:
  - Verifies **Q1** (`storageMatrix` + `recommendations`), **Q2** (`peakComparison` Normal vs. Storm & bulkhead `isolation`), and **Q3** (`grid` regional anomalies, EN 50160 voltage violations, `hourlyProfile`, `faultsByRegion`, and `topMeters`).

---

## 12. Development

| Part | Commands |
|---|---|
| Backend (Java 21, Maven) | `cd filegrid-api && mvn test` — 45 tests: streaming AES-GCM (round trips, tamper, truncation, swapped blobs), envelope keys, S3 adapter single-PUT/multipart/abort against an in-memory S3, FTP adapter against an embedded FTP server, policy rules, circuit breaker, chunk assembly, and a full application-context test (security chain, JWT tampering, API-key scopes, async bulkhead dispatch, Prometheus) that runs without any database. `mvn spring-boot:run` with `DB_URL`, `MASTER_KEY`, … (see `application.yml`). |
| UI | `cd filegrid-ui && npm ci && npm run dev` (proxies `/api` to `FILEGRID_API`, default `http://localhost:8080`); `npm run build` type-checks and bundles. |
| Simulator | `FILEGRID_BASE_URL=http://localhost:8080 FILEGRID_API_KEY=… python3 simulator/simulator.py` (standard library only). |
| End-to-end | `./scripts/smoke-test.sh` against the running stack. |

Configuration lives in `filegrid-api/src/main/resources/application.yml`:

| Setting | Controls |
|---|---|
| `filegrid.bulkhead.*` | bulkhead sizes per category |
| `filegrid.upload.chunk-size` | resumable chunk size |
| `filegrid.download.pre-verify-max-bytes` | download pre-verify threshold |
| `filegrid.alerts.*` | alert thresholds |
| `filegrid.retention.*` | retention of traces and operation logs |

---

## 13. Design decisions & trade-offs

- **Separate `blobstore-db` from the metadata DB.** If the DB *storage backend* were FileGrid's own database, its outage would stop every category. Two instances keep "a storage goes down" independent from "FileGrid goes down".
- **`pgsty/minio` image.** Upstream `minio/minio` images are no longer pullable anonymously. `pgsty/minio` is the community-maintained build of the same server (same CLI, env vars and S3 API), pinned to a release tag. Any S3-compatible server works: only `S3_ENDPOINT` changes.
- **Operation log in PostgreSQL alongside Prometheus.** Prometheus serves Grafana. The DB fact table gives cluster-wide percentiles for the UI, the alert evaluator (one elected replica, advisory lock) and long-horizon analytics (storm vs normal, storage suitability), and it survives restarts.
- **Chunks staged on a shared volume** rather than in a storage backend. Uploads don't depend on the availability of the backend they're heading to; the volume is shared by all replicas on the host (on Kubernetes: an RWX volume, or swap to object-store staging).
- **Synchronous `complete` for small files, async for big ones.** Fault records are confirmed in the same request (immediate availability). Drone videos return `202` and the UI polls, so there are no gateway timeouts on 1 GB assemblies.
- **Simulator with zero dependencies.** It is easy to audit and starts instantly. Its retry queue is in memory: it is lossless while the process lives, and a real head-end would persist it.

**Next steps for production:**

- scaling the API on bulkhead queue depth (KEDA) instead of CPU/memory, now that it runs on Kubernetes with a CPU/memory HPA;
- Loki for logs (the JSON format is ready);
- a KMS/HSM for the master key, with rotation via `key_id`;
- per-user RBAC (dispatcher / field / connections officer) via OIDC;
- HA PostgreSQL and MinIO in erasure-coded mode;
- object-lock/WORM for audit exports.

---

## 14. Repository layout

```
start.sh                       single command: secrets, k3d cluster, images, whole stack on Kubernetes (+ HPA); --compose for Docker Compose
docker-compose.yml             the same topology for Compose mode (internal networks)
.env.example                   variable names only (no secrets)
config/routing-policies.yml    seed routing policies
gateway/                       nginx TLS gateway (cert bootstrap, LB, streaming)
filegrid-api/                  Spring Boot service
  src/main/java/ro/ppc/filegrid/
    storage/   S3 / FTP / DB adapters, gateway, circuit breaker, health, chaos
    files/     ingest pipeline (routing, failover, hashing, encryption), verify, download
    upload/    resumable chunked uploads        meter/   idempotent meter ingestion
    crypto/    FGE1 streaming AES-256-GCM, envelope keys
    policy/    live routing policies            audit/   hash-chained audit log
    trace/     X-Trace-Id filter, span recorder metrics/  operation recorder, queries
    alert/     business alerts + evaluator      analytics/ recommendations, storm vs normal, grid
    bulkhead/  per-category executors           benchmark/, chaos/, simulator/, security/
  src/main/resources/db/migration/V1__init.sql
filegrid-ui/                   React dashboard (5 tabs)
simulator/                     smart meter + fault device simulator
observability/                 Prometheus config + alert rules, Grafana provisioning + dashboard
scripts/                       smoke-test.sh, security-test.sh, speed-test.sh, validate-spec.sh (any runtime),
                               k8s-test.sh (Kubernetes behaviour), lib-runtime.sh (finds the running stack), tamper-in-storage.sh
```
