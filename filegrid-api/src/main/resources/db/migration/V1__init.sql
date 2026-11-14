-- =============================================================================
-- FileGrid PPC — metadata schema (PostgreSQL 16)
-- =============================================================================

-- -----------------------------------------------------------------------------
-- Routing policies (seeded from config/routing-policies.yml, edited live)
-- -----------------------------------------------------------------------------
CREATE TABLE routing_policies (
    category             TEXT PRIMARY KEY
        CHECK (category IN ('METER_READINGS','FAULT_RECORDS','CONNECTION_DOCS','DRONE_VIDEOS')),
    primary_storage      TEXT NOT NULL CHECK (primary_storage  IN ('S3','FTP','DB')),
    fallback_storage     TEXT NOT NULL CHECK (fallback_storage IN ('S3','FTP','DB')),
    encryption_required  BOOLEAN NOT NULL,
    max_retries          INT NOT NULL CHECK (max_retries BETWEEN 0 AND 5),
    version              INT NOT NULL DEFAULT 1,
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by           TEXT NOT NULL DEFAULT 'seed',
    CHECK (primary_storage <> fallback_storage),
    CHECK (category <> 'CONNECTION_DOCS' OR encryption_required)
);

CREATE TABLE policy_history (
    id          BIGSERIAL PRIMARY KEY,
    category    TEXT NOT NULL,
    old_policy  JSONB,
    new_policy  JSONB NOT NULL,
    changed_by  TEXT NOT NULL,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    trace_id    TEXT
);

-- -----------------------------------------------------------------------------
-- File metadata — one row per stored file (all categories)
-- -----------------------------------------------------------------------------
CREATE TABLE files_metadata (
    id                 UUID PRIMARY KEY,
    category           TEXT NOT NULL,
    original_name      TEXT NOT NULL,
    content_type       TEXT,
    size_bytes         BIGINT NOT NULL,
    stored_size_bytes  BIGINT NOT NULL,
    original_sha256    CHAR(64) NOT NULL,
    stored_sha256      CHAR(64) NOT NULL,
    encrypted          BOOLEAN NOT NULL,
    encryption_alg     TEXT,
    wrapped_dek        TEXT,
    key_id             TEXT,
    storage_backend    TEXT NOT NULL,
    storage_key        TEXT NOT NULL,
    intended_storage   TEXT NOT NULL,
    failover           BOOLEAN NOT NULL DEFAULT false,
    status             TEXT NOT NULL DEFAULT 'AVAILABLE' CHECK (status IN ('AVAILABLE','CORRUPTED')),
    region             TEXT,
    severity           TEXT,
    attributes         JSONB NOT NULL DEFAULT '{}'::jsonb,
    uploaded_by        TEXT NOT NULL,
    trace_id           TEXT,
    idempotency_key    TEXT UNIQUE,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_verified_at   TIMESTAMPTZ,
    last_verify_ok     BOOLEAN,
    integrity_report   JSONB
);
CREATE INDEX idx_files_category_created ON files_metadata (category, created_at DESC);
CREATE INDEX idx_files_created          ON files_metadata (created_at DESC);
CREATE INDEX idx_files_storage          ON files_metadata (storage_backend);
CREATE INDEX idx_files_region           ON files_metadata (region) WHERE region IS NOT NULL;
CREATE INDEX idx_files_status           ON files_metadata (status) WHERE status <> 'AVAILABLE';

-- -----------------------------------------------------------------------------
-- Idempotency ledger for meter readings: zero loss, zero duplication.
-- A reading is first CLAIMED (PENDING), then written to storage, then
-- COMMITTED together with its metadata in one transaction.
-- -----------------------------------------------------------------------------
CREATE TABLE ingest_receipts (
    idempotency_key  TEXT PRIMARY KEY,
    status           TEXT NOT NULL CHECK (status IN ('PENDING','COMMITTED')),
    file_id          UUID,
    claimed_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    committed_at     TIMESTAMPTZ,
    duplicate_hits   INT NOT NULL DEFAULT 0,
    last_duplicate_at TIMESTAMPTZ
);

CREATE TABLE meter_readings (
    file_id          UUID PRIMARY KEY REFERENCES files_metadata(id),
    idempotency_key  TEXT NOT NULL UNIQUE,
    meter_id         TEXT NOT NULL,
    region           TEXT NOT NULL,
    reading_ts       TIMESTAMPTZ NOT NULL,
    kwh              NUMERIC(14,4) NOT NULL,
    voltage          NUMERIC(7,2) NOT NULL,
    anomaly_flag     BOOLEAN NOT NULL,
    anomaly_reason   TEXT,
    received_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (meter_id, reading_ts)
);
CREATE INDEX idx_meter_received ON meter_readings (received_at DESC);
CREATE INDEX idx_meter_region   ON meter_readings (region, received_at DESC);

-- -----------------------------------------------------------------------------
-- Immutable, hash-chained audit log
-- -----------------------------------------------------------------------------
CREATE TABLE audit_logs (
    id          BIGSERIAL PRIMARY KEY,
    ts          TIMESTAMPTZ NOT NULL,
    actor       TEXT NOT NULL,
    client_ip   TEXT,
    action      TEXT NOT NULL,
    file_id     UUID,
    category    TEXT,
    status      TEXT NOT NULL,
    trace_id    TEXT,
    details     TEXT,
    prev_hash   CHAR(64) NOT NULL,
    entry_hash  CHAR(64) NOT NULL
);
CREATE INDEX idx_audit_file ON audit_logs (file_id);
CREATE INDEX idx_audit_ts   ON audit_logs (ts DESC);

CREATE FUNCTION audit_logs_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'audit_logs is append-only (attempted %)', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_no_update_delete
    BEFORE UPDATE OR DELETE ON audit_logs
    FOR EACH ROW EXECUTE FUNCTION audit_logs_append_only();
CREATE TRIGGER trg_audit_no_truncate
    BEFORE TRUNCATE ON audit_logs
    FOR EACH STATEMENT EXECUTE FUNCTION audit_logs_append_only();

-- -----------------------------------------------------------------------------
-- Resumable chunked uploads
-- -----------------------------------------------------------------------------
CREATE TABLE upload_sessions (
    id            UUID PRIMARY KEY,
    category      TEXT NOT NULL,
    file_name     TEXT NOT NULL,
    content_type  TEXT,
    total_size    BIGINT NOT NULL,
    chunk_size    INT NOT NULL,
    total_chunks  INT NOT NULL,
    status        TEXT NOT NULL CHECK (status IN ('UPLOADING','ASSEMBLING','COMPLETED','FAILED','ABORTED','EXPIRED')),
    region        TEXT,
    severity      TEXT,
    attributes    JSONB NOT NULL DEFAULT '{}'::jsonb,
    file_id       UUID,
    error         TEXT,
    created_by    TEXT NOT NULL,
    trace_id      TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_upload_status ON upload_sessions (status, updated_at);

CREATE TABLE upload_chunks (
    upload_id    UUID NOT NULL REFERENCES upload_sessions(id) ON DELETE CASCADE,
    chunk_index  INT NOT NULL,
    size         INT NOT NULL,
    sha256       CHAR(64) NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (upload_id, chunk_index)
);

-- -----------------------------------------------------------------------------
-- Observability: operation facts (cluster-wide source for analytics/alerts)
-- -----------------------------------------------------------------------------
CREATE TABLE operation_log (
    id           BIGSERIAL PRIMARY KEY,
    ts           TIMESTAMPTZ NOT NULL,
    category     TEXT,
    storage      TEXT,
    operation    TEXT NOT NULL,
    status       TEXT NOT NULL,
    duration_ms  DOUBLE PRECISION NOT NULL,
    bytes        BIGINT NOT NULL DEFAULT 0,
    source       TEXT NOT NULL DEFAULT 'LIVE',
    meter_mode   TEXT,
    fault_mode   TEXT,
    trace_id     TEXT,
    instance     TEXT
);
CREATE INDEX idx_oplog_ts      ON operation_log (ts);
CREATE INDEX idx_oplog_cat_ts  ON operation_log (category, operation, ts);
CREATE INDEX idx_oplog_sto_ts  ON operation_log (storage, operation, ts);

CREATE TABLE trace_spans (
    id           BIGSERIAL PRIMARY KEY,
    trace_id     TEXT NOT NULL,
    step         TEXT NOT NULL,
    started_at   TIMESTAMPTZ NOT NULL,
    duration_ms  DOUBLE PRECISION NOT NULL,
    status       TEXT NOT NULL,
    attributes   JSONB,
    instance     TEXT
);
CREATE INDEX idx_spans_trace   ON trace_spans (trace_id, started_at);
CREATE INDEX idx_spans_started ON trace_spans (started_at);

CREATE TABLE failover_events (
    id          BIGSERIAL PRIMARY KEY,
    ts          TIMESTAMPTZ NOT NULL DEFAULT now(),
    category    TEXT NOT NULL,
    from_storage TEXT NOT NULL,
    to_storage  TEXT NOT NULL,
    reason      TEXT,
    file_id     UUID,
    meter_mode  TEXT,
    fault_mode  TEXT,
    trace_id    TEXT
);
CREATE INDEX idx_failover_ts ON failover_events (ts);

-- -----------------------------------------------------------------------------
-- Business alerts (deduplicated across API replicas)
-- -----------------------------------------------------------------------------
CREATE TABLE alerts (
    id               BIGSERIAL PRIMARY KEY,
    dedupe_key       TEXT NOT NULL,
    rule             TEXT NOT NULL,
    severity         TEXT NOT NULL CHECK (severity IN ('INFO','WARNING','CRITICAL')),
    title            TEXT NOT NULL,
    message          TEXT NOT NULL,
    details          JSONB,
    first_seen       TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen        TIMESTAMPTZ NOT NULL DEFAULT now(),
    occurrences      INT NOT NULL DEFAULT 1,
    resolved_at      TIMESTAMPTZ,
    acknowledged_by  TEXT,
    acknowledged_at  TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_alerts_active ON alerts (dedupe_key) WHERE resolved_at IS NULL;
CREATE INDEX idx_alerts_first_seen ON alerts (first_seen DESC);

-- -----------------------------------------------------------------------------
-- Simulation periods (normal vs storm comparison), chaos flags, benchmarks
-- -----------------------------------------------------------------------------
CREATE TABLE simulation_periods (
    id          BIGSERIAL PRIMARY KEY,
    meter_mode  TEXT NOT NULL,
    fault_mode  TEXT NOT NULL,
    started_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    ended_at    TIMESTAMPTZ,
    changed_by  TEXT
);
CREATE UNIQUE INDEX uq_simulation_open ON simulation_periods ((ended_at IS NULL)) WHERE ended_at IS NULL;

CREATE TABLE chaos_flags (
    storage     TEXT PRIMARY KEY CHECK (storage IN ('S3','FTP','DB')),
    down        BOOLEAN NOT NULL DEFAULT false,
    latency_ms  INT NOT NULL DEFAULT 0,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by  TEXT
);
INSERT INTO chaos_flags (storage) VALUES ('S3'), ('FTP'), ('DB');

CREATE TABLE benchmark_runs (
    id            UUID PRIMARY KEY,
    status        TEXT NOT NULL,
    params        JSONB NOT NULL,
    results       JSONB,
    progress      INT NOT NULL DEFAULT 0,
    total_steps   INT NOT NULL DEFAULT 0,
    requested_by  TEXT NOT NULL,
    started_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at   TIMESTAMPTZ,
    error         TEXT
);
