# FileGrid PPC — Full System Architecture

FileGrid is the single secure entry point for files from the field: **meter readings, fault records, connection documents (PII) and drone videos**. For each category it decides where to store the file (S3, FTP or DB). It proves the stored bytes are unchanged, and it measures everything.

---

## 1. Global topology (networks, services, traffic)

```mermaid
flowchart TB
  subgraph OUT["OUTSIDE WORLD"]
    BR["Browser users<br/>dispatch, field teams, connections officers"]
    DEV["Smart meters and substation devices<br/>HTTPS + X-API-Key"]
  end

  subgraph EDGE["edge-net - the ONLY published ports (80, 443)"]
    GW["gateway - Nginx 1.28<br/>TLS 1.2/1.3 + HSTS, HTTP to HTTPS redirect<br/>least-conn load balancer, DNS re-resolve of replicas<br/>request streaming (no buffering of 1 GB bodies)<br/>login rate limit, /actuator never proxied<br/>local CA + cert generated at first start"]
  end

  subgraph APPNET["app-net - internal: true"]
    UI["filegrid-ui<br/>React 19 + Vite + Tailwind 4<br/>served by nginx, 5 tabs"]
    subgraph REPL["filegrid-api replicas (stateless, --scale N)"]
      API1["API #1"]
      API2["API #2"]
      APIN["API #N"]
    end
    SIM["simulator - Python stdlib<br/>meters NORMAL 5/s, STORM 50/s<br/>fault-record devices, duplicate replay<br/>in-memory retry queue"]
    PROM["Prometheus v3.5<br/>DNS service discovery<br/>alert rules"]
    GRAF["Grafana 12.1<br/>provisioned dashboard"]
    STG[("shared staging volume<br/>5 MB upload chunks")]
  end

  subgraph STORENET["storage-net - internal: true, reachable ONLY by filegrid-api"]
    PG[("postgres 16 - metadata DB<br/>files_metadata, routing_policies, audit_logs<br/>idempotency ledger, operation log<br/>trace_spans, alerts, benchmarks, wrapped keys")]
    S3[("MinIO - S3 backend<br/>AWS SDK v2 multipart")]
    FTP[("vsftpd - FTP backend<br/>passive mode")]
    BDB[("blobstore-db - postgres 16<br/>DB backend: Large Objects")]
  end

  BR -- "HTTPS" --> GW
  DEV -. "HTTPS + X-API-Key" .-> GW
  SIM -- "HTTPS + X-API-Key, verifies local CA" --> GW
  GW -- "/" --> UI
  GW -- "/api/v1" --> API1 & API2 & APIN
  GW -- "/grafana/" --> GRAF
  API1 & API2 & APIN --> PG
  API1 & API2 & APIN --> S3
  API1 & API2 & APIN --> FTP
  API1 & API2 & APIN --> BDB
  API1 & API2 & APIN <--> STG
  API1 -. "control mode / duplicates" .-> SIM
  PROM -- "scrape /actuator/prometheus" --> API1 & API2 & APIN
  GRAF -- "queries" --> PROM
```

### Service cheat-sheet

| Service | Tech | What it does | Why it exists |
|---|---|---|---|
| **gateway** | Nginx | TLS termination, redirect, load balancing, streamed uploads, rate limit, hides `/actuator` | The only door to the system |
| **filegrid-api** | Spring Boot 3.5, Java 21 | All business logic (see section 2) | Stateless core, scales horizontally |
| **filegrid-ui** | React + Tailwind | Dashboard: Files, Policies, Observability, Demo & Chaos, Business & Grid | Operator interface |
| **postgres** | PostgreSQL 16 | FileGrid metadata, audit, policies, analytics | Not a storage backend, so storage outages never take FileGrid down |
| **blobstore-db** | PostgreSQL 16 | **DB storage backend** (Large Objects) | Separate instance, so "DB storage down" is independent from "FileGrid down" |
| **minio** | S3 server | **S3 storage backend** | Object storage |
| **ftp-server** | vsftpd | **FTP storage backend** | Cheap bulk storage |
| **simulator** | Python | Generates meter and fault traffic, storm mode, duplicate replay | Demo and load generation |
| **prometheus / grafana** | v3.5 / 12.1 | Metrics scraping and dashboards | Operations visibility |

---

## 2. Inside `filegrid-api` — module map

```mermaid
flowchart LR
  subgraph IN["Ingress and security"]
    SEC["security/<br/>JWT users (8 h, HS256)<br/>API key to role INGEST<br/>download tickets (2 min, one file)<br/>login rate limit"]
    TRC["trace/<br/>X-Trace-Id filter<br/>MDC JSON logs<br/>trace_spans recorder"]
  end

  subgraph CTRL["Controllers"]
    MET["meter/<br/>idempotent ingest"]
    FIL["files/<br/>single upload, search<br/>verify, download"]
    UPL["upload/<br/>resumable chunks"]
    POL["policy/<br/>live routing policies"]
  end

  BH["bulkhead/<br/>one executor + queue per category<br/>meter 16/400, fault 8/200<br/>docs 6/100, drone 3/50<br/>full queue returns 429 + Retry-After"]

  subgraph CORE["Core engine"]
    ROUTE["files/ ingest pipeline<br/>policy lookup, retry, failover<br/>SHA-256 DigestInputStream"]
    CRY["crypto/<br/>FGE1 streaming AES-256-GCM<br/>envelope keys (master wraps data keys)"]
    SG["storage/ StorageGateway<br/>circuit breaker per backend<br/>chaos switches, metrics"]
    S3A["S3StorageAdapter"]
    FTPA["FtpStorageAdapter"]
    DBA["DbStorageAdapter"]
  end

  subgraph OBS["Measurement and decisions"]
    MTR["metrics/<br/>operation recorder<br/>p50/p95/p99, throughput"]
    ALR["alert/<br/>evaluator (cluster-elected)<br/>immediate alerts"]
    ANA["analytics/<br/>storage suitability<br/>storm vs normal<br/>grid insights"]
    BEN["benchmark/<br/>10 KB, 2 MB, 64 MB runs"]
    AUD["audit/<br/>append-only, hash-chained"]
    CHA["chaos/<br/>outage toggle, tamper"]
    SIMC["simulator/ control client"]
  end

  SEC --> CTRL
  TRC --> CTRL
  CTRL --> BH --> ROUTE
  ROUTE --> CRY --> SG
  ROUTE --> SG
  SG --> S3A & FTPA & DBA
  ROUTE --> MTR
  ROUTE --> AUD
  SG --> MTR
  MTR --> ALR
  MTR --> ANA
  BEN --> ROUTE
  CHA --> SG
  POL --> ROUTE
```

---

## 3. Write path (any file, streamed with constant memory)

```mermaid
sequenceDiagram
  autonumber
  participant C as Client (UI or device)
  participant G as Gateway
  participant A as filegrid-api
  participant B as Category bulkhead
  participant P as Policy table (2 s cache)
  participant X as Crypto (FGE1)
  participant S as Primary storage
  participant F as Fallback storage
  participant D as Metadata DB
  C->>G: upload over HTTPS
  G->>A: proxied and streamed, X-Trace-Id set
  A->>A: authenticate (JWT or API key)
  A->>B: submit to fault/meter/docs/drone executor
  Note over A,B: Tomcat thread is released (CompletableFuture)
  B->>P: POLICY_RESOLVED (primary, fallback, encrypt?, maxRetries)
  B->>X: stream, SHA-256(original), AES-256-GCM, SHA-256(stored)
  X->>S: write via StorageGateway
  alt primary fails 1+maxRetries times, or circuit open, or chaos-disabled
    X->>F: FAILOVER: re-stream with a FRESH data key
    F-->>X: ok
    Note over X,F: failover event persisted, counted and alerted
  else success
    S-->>X: ok
  end
  B->>D: METADATA_COMMITTED in ONE transaction (hashes, real location, intended location, wrapped key)
  A-->>C: 201 + file id + SHA-256 + trace id
```

Trace steps recorded to `trace_spans`: `RECEIVED → QUEUED → POLICY_RESOLVED → ENCRYPTING → STORAGE_WRITE (→ FAILOVER) → METADATA_COMMITTED`.

---

## 4. Per-category behaviour

```mermaid
flowchart TD
  IN["Incoming data"] --> CAT{"Category?"}

  CAT -->|"METER_READINGS<br/>1-50 KB JSON"| M1["POST /meter-readings<br/>API key"]
  M1 --> M2["key = X-Idempotency-Key<br/>or SHA-256(meterId + timestamp)"]
  M2 --> M3{"CLAIM key<br/>INSERT ... ON CONFLICT DO NOTHING"}
  M3 -->|"already stored"| M4["200 duplicate=true<br/>original receipt, 0 rows written"]
  M3 -->|"in flight elsewhere"| M5["409 in-flight"]
  M3 -->|"claimed"| M6["store blob"]
  M6 -->|"store fails"| M7["release claim<br/>meter retries, nothing lost"]
  M6 -->|"ok"| M8["commit metadata + analytics row + ledger<br/>one transaction<br/>UNIQUE(idempotency_key) and UNIQUE(meter_id, reading_ts) as backstop"]
  M8 --> M9["201 Created"]

  CAT -->|"FAULT_RECORDS<br/>1-10 MB"| F1["UI or device upload"]
  F1 --> F2["fault-executor bulkhead"]
  F2 --> F3["synchronous complete, within 20 s<br/>available to dispatch immediately<br/>p95 over 2 s raises an alert"]

  CAT -->|"CONNECTION_DOCS<br/>0.1-10 MB, PII"| D1["UI upload"]
  D1 --> D2["encryption REQUIRED<br/>enforced in API and DB CHECK"]
  D2 --> D3["AES-256-GCM before any backend"]
  D3 --> D4["every UPLOAD, DOWNLOAD, VERIFY, TAMPER,<br/>POLICY_CHANGE and LOGIN audited<br/>hash-chained"]

  CAT -->|"DRONE_VIDEOS<br/>100 MB - 1 GB+"| V1["resumable chunked upload"]
  V1 --> V2["5 MB chunks to shared staging volume"]
  V2 --> V3["complete returns 202<br/>drone-executor assembles lazily<br/>(SequenceInputStream), UI polls"]
```

---

## 5. Resumable upload (unstable field links)

```mermaid
sequenceDiagram
  autonumber
  participant UI as Browser (uploader.ts)
  participant API as filegrid-api
  participant ST as Staging volume (shared by replicas)
  participant BH as drone-executor
  participant BK as Storage backend
  UI->>API: POST /uploads/init (name, size, category)
  API-->>UI: uploadId + chunk size (5 MB)
  loop each chunk
    UI->>API: PATCH /uploads/{id}/chunk?index=N + X-Chunk-Sha256
    API->>API: verify chunk hash
    API->>ST: write chunk N, record as acknowledged
    alt link killed or 5xx
      UI->>UI: retry with exponential backoff
    end
  end
  Note over UI,API: Page reload: GET /uploads/{id} returns acknowledged chunk list, so only the missing chunks are re-sent
  UI->>API: POST /uploads/{id}/complete
  API-->>UI: 202 Accepted
  API->>BH: assemble chunks as a lazy SequenceInputStream
  BH->>BK: stream through hash, encrypt (if required) and storage router
  UI->>API: poll GET /files/{id} until STORED
```

---

## 6. Read path and integrity guarantee

```mermaid
flowchart TD
  A["User clicks Download"] --> B["POST /files/{id}/download-ticket<br/>2-minute JWT scoped to ONE file"]
  B --> C["GET /files/{id}/content?ticket=..."]
  C --> D{"Size at most 64 MB?"}
  D -->|"yes"| E["PRE-VERIFY entire file first<br/>nothing sent until it matches"]
  D -->|"no"| F["Verify WHILE streaming<br/>the final 64 KB block is held back<br/>until the hash matches"]
  E --> G{"Hash match?"}
  F --> G
  G -->|"yes"| H["Decrypt (if FGE1) and stream to client<br/>audit DOWNLOAD"]
  G -->|"no"| I["Mark file CORRUPTED (quarantine)<br/>CRITICAL alert INTEGRITY_FAILURE<br/>store proof: expected vs actual hash,<br/>sizes, failed GCM segment and byte range<br/>download refused"]
```

**Verify integrity button** (`GET /files/{id}/verify`):

- It re-reads the stored bytes and recomputes `stored_sha256`.
- For encrypted files it also authenticates every GCM segment and recomputes `original_sha256`.
- The proof panel shows both hashes and `match`.

---

## 7. Encryption format (FGE1) and key hierarchy

```mermaid
flowchart LR
  subgraph KEYS["Key hierarchy"]
    MK["MASTER KEY (256-bit)<br/>only in API env, never in storage"]
    DK["Per-file DATA KEY<br/>fresh on every attempt"]
    WK["Wrapped data key<br/>AES-GCM, AAD = file id"]
    MK -- "wraps" --> WK
    DK -- "becomes" --> WK
    WK -- "stored in metadata DB" --> MDB[("postgres")]
  end

  subgraph FILE["FGE1 stored blob (in S3, FTP or DB)"]
    H["Header"] --> S1["Segment 1<br/>64 KB + tag"] --> S2["Segment 2<br/>64 KB + tag"] --> SN["Last segment<br/>(final flag)"]
  end

  N["Nonce per segment =<br/>7-byte random prefix + segment counter + last-segment flag<br/>detects reorder and truncation"]
  AAD["AAD = header + file id<br/>ciphertext cannot be swapped between files"]
  DK --> FILE
  N -.-> FILE
  AAD -.-> FILE
```

A single GCM pass over 1 GB cannot be decrypted in constant memory, because the JDK buffers until the tag. Segmenting the file is what keeps encrypted large files streamable.

---

## 8. Routing policy, failover and circuit breaker

```mermaid
stateDiagram-v2
  [*] --> Resolve: write request
  Resolve --> TryPrimary: policy = primary, fallback, encryption, maxRetries
  TryPrimary --> Done: success
  TryPrimary --> Backoff: failure and attempts left
  Backoff --> TryPrimary: exponential backoff
  TryPrimary --> TryFallback: attempts exhausted, or circuit OPEN, or chaos-disabled
  TryFallback --> Done: success (marked failover)
  TryFallback --> Failed: also fails (503 or error)
  Done --> [*]: commit real location in files_metadata.storage_backend
  Failed --> [*]
```

```mermaid
stateDiagram-v2
  [*] --> CLOSED
  CLOSED --> OPEN: 3 consecutive failures
  OPEN --> HALF_OPEN: after 10 s
  HALF_OPEN --> CLOSED: probe succeeds
  HALF_OPEN --> OPEN: probe fails
  note right of OPEN
    Storms fail over instantly,
    no timeout cost
  end note
```

- **Policies are data, not code.** They live in the `routing_policies` table, seeded from `config/routing-policies.yml`.
- **Edit and audit.** `PUT /policies/{category}` or the Policies tab edits them live, versioned and audited.
- **Cache.** The cache is 2 s and cluster-wide.
- **Where a file lives.** `intended_storage` keeps the policy's choice and `storage_backend` keeps the real location.

### Storage adapters

| Adapter | Streaming strategy |
|---|---|
| **S3 (MinIO)** | Single PUT for small objects. Otherwise multipart with one reusable 8 MB part buffer, aborted on failure. SDK retries are disabled because FileGrid's router owns retries. |
| **FTP** | Binary passive mode. Uploads to `key.part-xxxx` then renames atomically. Concurrency is capped to the passive port range. |
| **DB** | PostgreSQL Large Objects in 256 KB `lo_read`/`lo_write` slices. No giant BYTEA. In-place tamper via `lo_lseek`. |

---

## 9. Bulkheads (isolation under a 10x storm)

```mermaid
flowchart LR
  REQ["Incoming requests"] --> R{"Route by category"}
  R --> ME["meter-executor<br/>16 threads / queue 400"]
  R --> FE["fault-executor<br/>8 / 200"]
  R --> DE["docs-executor<br/>6 / 100"]
  R --> VE["drone-executor<br/>3 / 50"]
  ME -->|"STORM 10x fills this only"| FULL["queue full<br/>429 + Retry-After<br/>(meter only, retried idempotently)"]
  FE --> OK1["unaffected: p95 stays flat"]
  DE --> OK2["unaffected"]
  VE --> OK3["unaffected"]
```

---

## 10. Observability, alerting and decisions

```mermaid
flowchart TB
  subgraph SRC["Data sources"]
    OPS["every operation<br/>ingest, write, read, verify, delete"]
    TRC["trace spans"]
    HP["health probe every 5 s per backend"]
  end

  OPS --> MIC["Micrometer metrics<br/>filegrid_operation_duration_seconds<br/>filegrid_operation_bytes_total<br/>filegrid_storage_up<br/>filegrid_failover_total<br/>filegrid_meter_duplicates_total<br/>filegrid_integrity_failures_total<br/>filegrid_bulkhead_*"]
  OPS --> OPLOG[("operation log in PostgreSQL<br/>tagged with simulator regime")]
  TRC --> SPANS[("trace_spans in PostgreSQL")]

  MIC --> PROM["Prometheus<br/>+ alerts.yml rules"]
  PROM --> GRAF["Grafana<br/>health, p50/p95/p99, throughput,<br/>bulkheads, requests per replica, JVM heap"]

  OPLOG --> EVAL["Alert evaluator<br/>one replica elected via advisory lock"]
  HP --> EVAL
  EVAL --> ALERTS[("alerts table<br/>deduplicated across replicas")]
  ALERTS --> BANNER["UI banner"]
  ALERTS --> LOGS["structured ERROR/WARN logs"]
  ALERTS --> HOOK["optional webhook (Slack-compatible)"]

  OPLOG --> AN["analytics/summary"]
  BENCH["benchmark runs"] --> AN
  AN --> R1["1. Storage recommendation per category<br/>with evidence + Apply in one click"]
  AN --> R2["2. Storm vs normal day<br/>isolation verdict"]
  AN --> R3["3. Grid insights<br/>EN 50160 voltage violations, consumption spikes (over mean + 3 sigma),<br/>fault hotspots, meters to inspect"]
  SPANS --> TL["Trace explorer<br/>file timeline"]
```

### Business alert rules

| Rule | Fires when |
|---|---|
| `STORAGE_DOWN` | The 5 s health probe fails |
| `METER_ERRORS` | Any failed meter ingest in the last 60 s |
| `METER_DUPLICATES` | More than 30 duplicates per minute |
| `FAULT_LATENCY` | FAULT_RECORDS p95 is over 2 s across 5 min |
| `INTEGRITY_FAILURE` | Any verification fails |
| `FAILOVER` | The primary storage rejects writes (auto-resolves) |

---

## 11. Security layers

```mermaid
flowchart TB
  subgraph L1["1. Network"]
    N1["Only gateway publishes ports<br/>storage-net and app-net are internal: true<br/>/actuator never proxied"]
  end
  subgraph L2["2. Transport"]
    N2["TLS 1.2/1.3, HSTS, HTTP to HTTPS<br/>local CA generated at start, CA key deleted after signing"]
  end
  subgraph L3["3. Authentication"]
    N3["Users: login for JWT (8 h)<br/>Login rate-limited in nginx and in the API (10 failures / 5 min per IP)<br/>Devices: X-API-Key gives role INGEST<br/>(meter readings and fault records only)<br/>Downloads: 2-minute single-file ticket"]
  end
  subgraph L4["4. Data at rest"]
    N4["PII encrypted before leaving FileGrid (FGE1)<br/>keys in another DB, wrapped by a master key<br/>that exists only in the API env"]
  end
  subgraph L5["5. Audit"]
    N5["append-only (triggers reject UPDATE, DELETE, TRUNCATE)<br/>SHA-256 hash chain<br/>GET /audit/verify-chain pinpoints the first altered entry"]
  end
  subgraph L6["6. Secrets"]
    N6["start.sh generates .env with random secrets<br/>.env is git-ignored, nothing secret in the repo"]
  end
  L1 --> L2 --> L3 --> L4 --> L5 --> L6
```

---

## 12. Startup flow (`start.sh`)

```mermaid
flowchart LR
  A["./start.sh"] --> B[".env missing?"]
  B -->|"yes"| C["copy .env.example,<br/>fill every secret randomly<br/>(passwords, AES master key, JWT key, API key)"]
  B -->|"no"| K
  C --> K["download pinned k3d (+ kubectl),<br/>create the cluster, build + load images"]
  K --> D["kubectl apply: API (HPA 1-6), gateway, UI,<br/>PostgreSQL x2, MinIO, FTP, Prometheus, Grafana,<br/>simulator, notifier, NetworkPolicies<br/>(--compose: docker compose up --build -d)"]
  D --> E["CA + server cert generated once,<br/>kept in a Secret shared by all gateway pods"]
  D --> F["API runs Flyway V1__init.sql<br/>seeds routing policies"]
  E --> G["wait for HTTPS health"]
  F --> G
  G --> H["export filegrid-ca.crt<br/>print URLs + admin credentials"]
```

---

## 12a. Kubernetes deployment (default of `./start.sh`)

`./start.sh` runs the same stack as `docker-compose.yml` on a one-node k3d cluster. The mapping from the Compose topology:

| Compose | Kubernetes |
|---|---|
| `filegrid-api` (`--scale N`) | Deployment behind a **headless Service** (DNS returns every ready pod) with an HPA: **1 to 6 pods** on CPU (60 % of 500 m) and memory (820 Mi). Scale-up: +2 pods per 30 s. Scale-down: after 10 calm minutes, 1 pod per 2 min. Pods get 330 s and a 10 s `preStop` sleep to finish transfers; a PodDisruptionBudget and `maxUnavailable: 0` rolling updates keep the API available |
| `gateway` | Deployment (HPA 1 to 3) behind the only `LoadBalancer` Service. The nginx resolver is the cluster DNS and the upstream uses the API's fully qualified headless name (nginx ignores search domains), so `least_conn` balances **per request over every pod** and picks up new pods within 5 s. The CA and server certificate are generated once and kept in a Secret, so all gateway pods present the same certificate |
| `postgres`, `blobstore-db`, `minio`, `ftp-server` | one StatefulSet each with a PersistentVolumeClaim. The FTP Service is headless: through a ClusterIP the passive data connections would go to the Service address, where only port 21 exists |
| `upload-staging` volume | one PVC mounted by every API pod (hence a one-node cluster) |
| `internal: true` networks | NetworkPolicies: storage pods accept traffic only from the API; the API only from the gateway, Prometheus and the notifier |
| `prometheus` DNS discovery | Kubernetes pod discovery (`job="filegrid-api"` and `instance` unchanged, so dashboards and alert rules work as before) |
| `simulator`, `discord-notifier` | single-replica Deployments (the notifier's watchdog and queue are in memory) |

Limits: the stateful backends are single instances, the API is capped at 6 pods by the PostgreSQL connection budget (40 + 24 connections per pod against 300 and 200), and on local Docker the gateway sees the load balancer's address instead of the real client IP.

`scripts/k8s-test.sh` checks these claims by behaviour (see the README's *Tests* section).

---

## 13. UI tabs and what they drive

| Tab | Purpose | Main API calls |
|---|---|---|
| **Files** | Drag and drop, chunked uploads, filters, file details, verify, download, timeline | `/uploads/*`, `/files/*` |
| **Policies** | Edit routing per category, change history | `/policies` |
| **Observability** | Latency and throughput, bulkheads, trace explorer, alerts | `/metrics/*`, `/traces`, `/alerts` |
| **Demo & Chaos** | Simulator modes, duplicate batch, storage outage, tamper test, benchmark, unstable link | `/simulator/*`, `/chaos/*`, `/benchmark/*` |
| **Business & Grid** | Storage recommendations, storm vs normal, grid insights | `/analytics/summary` |

---

## 14. Authentication reality check

The only login today is the single admin account from `.env` (`FILEGRID_ADMIN_USER` and `FILEGRID_ADMIN_PASSWORD`). Per-user RBAC is listed as a future step. See [AuthController.java](file:///home/lucasserban/eestec_hackathon/filegrid-api/src/main/java/ro/ppc/filegrid/security/AuthController.java).
