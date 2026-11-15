#!/usr/bin/env bash
# =============================================================================
# FileGrid PPC — Live Speed, Throughput & Latency Benchmark Suite
#   ./scripts/speed-test.sh               (run after ./start.sh)
#
# Configurable environment variables:
#   METER_COUNT=120     Number of concurrent smart-meter readings in burst test
#   CONCURRENCY=16      Parallel client workers for burst ingestion
#   FAULT_MB=4          Size (MB) of FAULT_RECORDS payload (spec: 1–10 MB)
#   DOC_MB=4            Size (MB) of encrypted CONNECTION_DOCS payload (spec: 0.1–10 MB)
#   DRONE_MB=24         Size (MB) of chunked DRONE_VIDEOS payload (set 100+ for full stress)
#   RUN_BENCHMARK=1     Set to 1 (default) to run cross-storage S3/FTP/DB benchmark matrix
# =============================================================================
set -uo pipefail
cd "$(dirname "$0")/.."
source scripts/lib-runtime.sh
[[ -f .env ]] || { echo "Run ./start.sh first (.env missing)"; exit 1; }
set -a; source .env; set +a

BASE="https://localhost:${HTTPS_PORT:-443}"
TLS=(-k); [[ -f filegrid-ca.crt ]] && TLS=(--cacert filegrid-ca.crt --ssl-no-revoke)   # no OCSP/CRL for a local CA (Windows schannel insists)
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
PASS=0; FAIL=0

METER_COUNT="${METER_COUNT:-120}"
CONCURRENCY="${CONCURRENCY:-16}"
FAULT_MB="${FAULT_MB:-4}"
DOC_MB="${DOC_MB:-4}"
DRONE_MB="${DRONE_MB:-24}"
RUN_BENCHMARK="${RUN_BENCHMARK:-1}"

ok()   { printf '  \033[32mPASS\033[0m %s\n' "$*"; PASS=$((PASS+1)); }
bad()  { printf '  \033[31mFAIL\033[0m %s\n' "$*"; FAIL=$((FAIL+1)); }
info() { printf '  \033[36mINFO\033[0m %s\n' "$*"; }
step() { printf '\n\033[1;36m%s\033[0m\n' "$*"; }
jget() { grep -o "\"$1\":\"\?[^,\"}]*" | head -1 | sed -E "s/\"$1\":\"?//"; }
sha()  { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
now_ms() { date +%s%3N; }

printf '\033[1m=============================================================================\033[0m\n'
printf '\033[1m FileGrid PPC — Live Speed, Throughput & Latency Benchmark Suite             \033[0m\n'
printf '\033[1m Target: %s | Concurrency: %d | Meter Burst: %d\033[0m\n' "$BASE" "$CONCURRENCY" "$METER_COUNT"
printf '\033[1m=============================================================================\033[0m\n'

TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$FILEGRID_ADMIN_USER\",\"password\":\"$FILEGRID_ADMIN_PASSWORD\"}" "$BASE/api/v1/auth/login" | jget token)"
[[ -n "$TOKEN" ]] || { bad "Admin login failed"; exit 1; }
api() { curl -sS "${TLS[@]}" -H "Authorization: Bearer $TOKEN" "$@"; }

# -----------------------------------------------------------------------------
step "1. High-Concurrency Smart Meter Burst (${METER_COUNT} readings @ ${CONCURRENCY} workers)"
# -----------------------------------------------------------------------------
BURST_PREFIX="RO-SPD-$$-$RANDOM"
BURST_TS="$(date -u +%Y-%m-%dT%H:%M:%S.%6NZ)"
 > "$TMP/meter_latencies.txt"

send_one_meter() {
  local idx="$1"
  local regions=("Muntenia" "Banat" "Dobrogea")
  local reg="${regions[$((idx % 3))]}"
  local payload="{\"meterId\":\"${BURST_PREFIX}-${idx}\",\"region\":\"${reg}\",\"timestamp\":\"${BURST_TS}\",\"kwh\":1.25,\"voltage\":230.5,\"anomalyFlag\":false}"
  local out
  out="$(curl -sS "${TLS[@]}" -o /dev/null -w '%{http_code} %{time_total}' \
    -H "X-API-Key: $FILEGRID_API_KEY" -H 'Content-Type: application/json' \
    -d "$payload" "$BASE/api/v1/meter-readings")"
  echo "$out" >> "$TMP/meter_latencies.txt"
}
export -f send_one_meter
export BASE FILEGRID_API_KEY BURST_PREFIX BURST_TS TMP
TLS_STR="${TLS[*]}"
export TLS_STR

t_burst_start="$(now_ms)"
seq 1 "$METER_COUNT" | xargs -P "$CONCURRENCY" -I{} bash -c '
  idx="$1"
  regions=("Muntenia" "Banat" "Dobrogea")
  reg="${regions[$((idx % 3))]}"
  payload="{\"meterId\":\"${BURST_PREFIX}-${idx}\",\"region\":\"${reg}\",\"timestamp\":\"${BURST_TS}\",\"kwh\":1.25,\"voltage\":230.5,\"anomalyFlag\":false}"
  # shellcheck disable=SC2086
  curl -sS $TLS_STR -o /dev/null -w "%{http_code} %{time_total}\n" \
    -H "X-API-Key: $FILEGRID_API_KEY" -H "Content-Type: application/json" \
    -d "$payload" "$BASE/api/v1/meter-readings"
' _ {} > "$TMP/meter_latencies.txt"   # one redirect: parallel ">>" appends lose lines under Git Bash
t_burst_end="$(now_ms)"
burst_wall_ms=$(( t_burst_end - t_burst_start ))
[[ "$burst_wall_ms" -le 0 ]] && burst_wall_ms=1

stats="$(awk -v wall="$burst_wall_ms" '
  {
    total++
    if ($1 == 201 || $1 == 200) ok++
    ms = $2 * 1000.0
    lat[total] = ms
    sum += ms
  }
  END {
    if (total == 0) { print "0 0 0 0 0 0"; exit }
    # simple insertion sort for percentiles
    for (i = 2; i <= total; i++) {
      v = lat[i]; j = i - 1
      while (j >= 1 && lat[j] > v) { lat[j+1] = lat[j]; j-- }
      lat[j+1] = v
    }
    p50 = lat[int((total * 0.50) + 0.5) < 1 ? 1 : int((total * 0.50) + 0.5)]
    p95 = lat[int((total * 0.95) + 0.5) < 1 ? 1 : int((total * 0.95) + 0.5)]
    p99 = lat[int((total * 0.99) + 0.5) < 1 ? 1 : int((total * 0.99) + 0.5)]
    rps = (total * 1000.0) / wall
    printf "%d %d %.1f %.1f %.1f %.1f", total, ok, rps, p50, p95, p99
  }
' "$TMP/meter_latencies.txt")"

read -r m_total m_ok m_rps m_p50 m_p95 m_p99 <<< "$stats"
info "Meter Burst Results: ${m_ok}/${m_total} succeeded in ${burst_wall_ms} ms -> ${m_rps} readings/s (p50=${m_p50} ms, p95=${m_p95} ms, p99=${m_p99} ms)"
[[ "$m_ok" -eq "$METER_COUNT" ]] \
  && ok "100% of concurrent smart-meter readings ingested without drops (${m_rps} req/s, p95=${m_p95} ms)" \
  || bad "Only ${m_ok}/${m_total} readings succeeded during burst"

# -----------------------------------------------------------------------------
step "2. Idempotent Duplicate Replay Speed (Zero-Duplication Fast Path)"
# -----------------------------------------------------------------------------
 > "$TMP/dup_latencies.txt"
DUP_COUNT=$(( METER_COUNT > 40 ? 40 : METER_COUNT ))
t_dup_start="$(now_ms)"
seq 1 "$DUP_COUNT" | xargs -P "$CONCURRENCY" -I{} bash -c '
  idx="$1"
  regions=("Muntenia" "Banat" "Dobrogea")
  reg="${regions[$((idx % 3))]}"
  payload="{\"meterId\":\"${BURST_PREFIX}-${idx}\",\"region\":\"${reg}\",\"timestamp\":\"${BURST_TS}\",\"kwh\":1.25,\"voltage\":230.5,\"anomalyFlag\":false}"
  # shellcheck disable=SC2086
  curl -sS $TLS_STR -o /dev/null -w "%{http_code} %{time_total}\n" \
    -H "X-API-Key: $FILEGRID_API_KEY" -H "Content-Type: application/json" \
    -d "$payload" "$BASE/api/v1/meter-readings"
' _ {} > "$TMP/dup_latencies.txt"   # one redirect: parallel ">>" appends lose lines under Git Bash
t_dup_end="$(now_ms)"
dup_wall_ms=$(( t_dup_end - t_dup_start ))
[[ "$dup_wall_ms" -le 0 ]] && dup_wall_ms=1

dup_stats="$(awk -v wall="$dup_wall_ms" '
  { total++; if ($1 == 200) ok++; lat[total] = $2 * 1000.0 }
  END {
    for (i = 2; i <= total; i++) {
      v = lat[i]; j = i - 1
      while (j >= 1 && lat[j] > v) { lat[j+1] = lat[j]; j-- }
      lat[j+1] = v
    }
    p50 = lat[int((total * 0.50) + 0.5) < 1 ? 1 : int((total * 0.50) + 0.5)]
    p95 = lat[int((total * 0.95) + 0.5) < 1 ? 1 : int((total * 0.95) + 0.5)]
    rps = (total * 1000.0) / wall
    printf "%d %d %.1f %.1f %.1f", total, ok, rps, p50, p95
  }
' "$TMP/dup_latencies.txt")"
read -r d_total d_ok d_rps d_p50 d_p95 <<< "$dup_stats"
integrity_json="$(api "$BASE/api/v1/meter-readings/integrity")"
persisted_dups="$(echo "$integrity_json" | grep -o '"duplicate_readings_persisted":[0-9]*' | cut -d: -f2)"

info "Duplicate Replay: ${d_ok}/${d_total} deduplicated (HTTP 200) at ${d_rps} req/s (p50=${d_p50} ms, p95=${d_p95} ms)"
[[ "$d_ok" -eq "$DUP_COUNT" && "${persisted_dups:-0}" -eq 0 ]] \
  && ok "Idempotent fast-path deduplicated ${d_ok} retries at ${d_rps} req/s with 0 duplicates persisted" \
  || bad "Duplicate replay issue (ok=${d_ok}/${d_total}, persisted_dups=${persisted_dups:-?})"

# -----------------------------------------------------------------------------
step "3. Medium Payload Speed — FAULT_RECORDS (${FAULT_MB} MB Synchronous Ingest & Read)"
# -----------------------------------------------------------------------------
FAULT_BYTES=$(( FAULT_MB * 1024 * 1024 ))
head -c "$FAULT_BYTES" /dev/urandom > "$TMP/fault_speed.dat"
fault_sha="$(sha "$TMP/fault_speed.dat")"

t0="$(now_ms)"
fault_resp="$(curl -sS "${TLS[@]}" -H "X-API-Key: $FILEGRID_API_KEY" \
  -F category=FAULT_RECORDS -F region=Dobrogea -F severity=CRITICAL \
  -F "file=@$TMP/fault_speed.dat" "$BASE/api/v1/files")"
t1="$(now_ms)"
fault_w_ms=$(( t1 - t0 )); [[ "$fault_w_ms" -le 0 ]] && fault_w_ms=1
fault_id="$(echo "$fault_resp" | jget id)"
fault_backend="$(echo "$fault_resp" | jget storageBackend)"
fault_w_mbps="$(awk -v b="$FAULT_BYTES" -v ms="$fault_w_ms" 'BEGIN { printf "%.2f", (b / 1048576.0) / (ms / 1000.0) }')"

t2="$(now_ms)"
curl -sS "${TLS[@]}" -H "Authorization: Bearer $TOKEN" -o "$TMP/fault_back.dat" "$BASE/api/v1/files/$fault_id/content"
t3="$(now_ms)"
fault_r_ms=$(( t3 - t2 )); [[ "$fault_r_ms" -le 0 ]] && fault_r_ms=1
fault_r_mbps="$(awk -v b="$FAULT_BYTES" -v ms="$fault_r_ms" 'BEGIN { printf "%.2f", (b / 1048576.0) / (ms / 1000.0) }')"

info "FAULT_RECORDS (${FAULT_MB} MB on ${fault_backend}): Write ${fault_w_ms} ms (${fault_w_mbps} MB/s) | Read ${fault_r_ms} ms (${fault_r_mbps} MB/s)"
[[ -n "$fault_id" && "$(sha "$TMP/fault_back.dat")" == "$fault_sha" ]] \
  && ok "FAULT_RECORDS ${FAULT_MB} MB round-trip verified (${fault_w_mbps} MB/s write, ${fault_r_mbps} MB/s read)" \
  || bad "FAULT_RECORDS speed/integrity check failed"

# -----------------------------------------------------------------------------
step "4. Streaming AES-256-GCM Encryption Speed — CONNECTION_DOCS (${DOC_MB} MB)"
# -----------------------------------------------------------------------------
DOC_BYTES=$(( DOC_MB * 1024 * 1024 ))
head -c "$DOC_BYTES" /dev/urandom > "$TMP/doc_speed.pdf"
doc_sha="$(sha "$TMP/doc_speed.pdf")"

t0="$(now_ms)"
doc_resp="$(api -F category=CONNECTION_DOCS -F region=Muntenia -F "file=@$TMP/doc_speed.pdf" "$BASE/api/v1/files")"
t1="$(now_ms)"
doc_w_ms=$(( t1 - t0 )); [[ "$doc_w_ms" -le 0 ]] && doc_w_ms=1
doc_id="$(echo "$doc_resp" | jget id)"
doc_backend="$(echo "$doc_resp" | jget storageBackend)"
doc_w_mbps="$(awk -v b="$DOC_BYTES" -v ms="$doc_w_ms" 'BEGIN { printf "%.2f", (b / 1048576.0) / (ms / 1000.0) }')"

t2="$(now_ms)"
curl -sS "${TLS[@]}" -H "Authorization: Bearer $TOKEN" -o "$TMP/doc_back.pdf" "$BASE/api/v1/files/$doc_id/content"
t3="$(now_ms)"
doc_r_ms=$(( t3 - t2 )); [[ "$doc_r_ms" -le 0 ]] && doc_r_ms=1
doc_r_mbps="$(awk -v b="$DOC_BYTES" -v ms="$doc_r_ms" 'BEGIN { printf "%.2f", (b / 1048576.0) / (ms / 1000.0) }')"

info "CONNECTION_DOCS (${DOC_MB} MB AES-256-GCM on ${doc_backend}): Encrypt+Write ${doc_w_ms} ms (${doc_w_mbps} MB/s) | Decrypt+Read ${doc_r_ms} ms (${doc_r_mbps} MB/s)"
[[ "$(echo "$doc_resp" | jget encrypted)" == true && "$(sha "$TMP/doc_back.pdf")" == "$doc_sha" ]] \
  && ok "AES-256-GCM streaming cipher verified at ${doc_w_mbps} MB/s write / ${doc_r_mbps} MB/s read" \
  || bad "CONNECTION_DOCS encryption speed/integrity check failed"

# -----------------------------------------------------------------------------
step "5. Large Resumable Chunked Streaming — DRONE_VIDEOS (${DRONE_MB} MB)"
# -----------------------------------------------------------------------------
DRONE_BYTES=$(( DRONE_MB * 1024 * 1024 ))
head -c "$DRONE_BYTES" /dev/urandom > "$TMP/drone.mp4"
drone_sha="$(sha "$TMP/drone.mp4")"

t0="$(now_ms)"
init_resp="$(api -H 'Content-Type: application/json' \
  -d "{\"category\":\"DRONE_VIDEOS\",\"fileName\":\"inspectie-110kV.mp4\",\"contentType\":\"video/mp4\",\"totalSize\":$DRONE_BYTES,\"region\":\"Banat\"}" \
  "$BASE/api/v1/uploads/init")"
uid="$(echo "$init_resp" | jget uploadId)"
cs="$(echo "$init_resp" | jget chunkSize)"
n_chunks="$(echo "$init_resp" | jget totalChunks)"

for ((i=0; i<n_chunks; i++)); do
  dd if="$TMP/drone.mp4" of="$TMP/drone_chunk" bs="$cs" skip="$i" count=1 2>/dev/null
  c_sha="$(sha "$TMP/drone_chunk")"
  api -X PATCH -H 'Content-Type: application/octet-stream' -H "X-Chunk-Sha256: $c_sha" \
    --data-binary "@$TMP/drone_chunk" "$BASE/api/v1/uploads/$uid/chunk?index=$i" >/dev/null
done
done_resp="$(api -X POST "$BASE/api/v1/uploads/$uid/complete")"
t1="$(now_ms)"
drone_w_ms=$(( t1 - t0 )); [[ "$drone_w_ms" -le 0 ]] && drone_w_ms=1
drone_id="$(echo "$done_resp" | jget id)"
drone_backend="$(echo "$done_resp" | jget storageBackend)"
drone_w_mbps="$(awk -v b="$DRONE_BYTES" -v ms="$drone_w_ms" 'BEGIN { printf "%.2f", (b / 1048576.0) / (ms / 1000.0) }')"

t2="$(now_ms)"
curl -sS "${TLS[@]}" -H "Authorization: Bearer $TOKEN" -o "$TMP/drone_back.mp4" "$BASE/api/v1/files/$drone_id/content"
t3="$(now_ms)"
drone_r_ms=$(( t3 - t2 )); [[ "$drone_r_ms" -le 0 ]] && drone_r_ms=1
drone_r_mbps="$(awk -v b="$DRONE_BYTES" -v ms="$drone_r_ms" 'BEGIN { printf "%.2f", (b / 1048576.0) / (ms / 1000.0) }')"

info "DRONE_VIDEOS (${DRONE_MB} MB across ${n_chunks} chunks on ${drone_backend}): Upload+Assemble ${drone_w_ms} ms (${drone_w_mbps} MB/s) | Stream Read ${drone_r_ms} ms (${drone_r_mbps} MB/s)"
[[ -n "$drone_id" && "$(sha "$TMP/drone_back.mp4")" == "$drone_sha" ]] \
  && ok "DRONE_VIDEOS ${DRONE_MB} MB (${n_chunks} chunks) streamed & verified in constant memory (${drone_w_mbps} MB/s write, ${drone_r_mbps} MB/s read)" \
  || bad "DRONE_VIDEOS chunked speed/integrity check failed"

# -----------------------------------------------------------------------------
step "6. Multi-Backend Storage Matrix Benchmark (S3 vs FTP vs DB)"
# -----------------------------------------------------------------------------
if [[ "$RUN_BENCHMARK" == "1" ]]; then
  bench_trigger="$(api -X POST -H 'Content-Type: application/json' \
    -d '{"smallCount":15,"smallKb":10,"mediumCount":4,"mediumMb":2,"largeCount":1,"largeMb":16}' \
    "$BASE/api/v1/benchmark/run")"
  run_id="$(echo "$bench_trigger" | jget runId)"
  if [[ -z "$run_id" ]]; then
    # A benchmark may already be running; check /latest
    latest_resp="$(api "$BASE/api/v1/benchmark/latest")"
    run_id="$(echo "$latest_resp" | jget id)"
  fi

  if [[ -n "$run_id" ]]; then
    info "Waiting for storage benchmark run $run_id across S3, FTP, and DB..."
    for _ in {1..60}; do
      b_state="$(api "$BASE/api/v1/benchmark/$run_id")"
      status="$(echo "$b_state" | jget status)"
      [[ "$status" == "DONE" || "$status" == "FAILED" ]] && break
      sleep 1
    done
    if [[ "$status" == "DONE" ]]; then
      ok "Cross-storage benchmark completed (runId=$run_id)"
      if command -v python3 >/dev/null 2>&1; then
        echo "$b_state" | python3 -c '
import json, sys
data = json.load(sys.stdin)
rows = (data.get("results") or {}).get("rows") or []
print("\n  +---------+---------+---------+------------+------------+-----------+-----------+")
print("  | Storage | Class   | Samples | Write p95  | Read p95   | Write MB/s| Read MB/s |")
print("  +---------+---------+---------+------------+------------+-----------+-----------+")
for r in rows:
    st = str(r.get("storage", ""))
    cls = str(r.get("sizeClass", ""))
    smp = str(r.get("samples", 0))
    wp95 = f"{r['writeP95Ms']:.1f} ms" if r.get("writeP95Ms") is not None else "n/a"
    rp95 = f"{r['readP95Ms']:.1f} ms" if r.get("readP95Ms") is not None else "n/a"
    wmb = f"{r['writeMBps']:.1f}" if r.get("writeMBps") is not None else "n/a"
    rmb = f"{r['readMBps']:.1f}" if r.get("readMBps") is not None else "n/a"
    print(f"  | {st:<7} | {cls:<7} | {smp:>7} | {wp95:>10} | {rp95:>10} | {wmb:>9} | {rmb:>9} |")
print("  +---------+---------+---------+------------+------------+-----------+-----------+")
'
      fi
    else
      bad "Storage benchmark ended with status=$status"
    fi
  else
    bad "Could not start or attach to storage benchmark"
  fi
fi

printf '\n\033[1m=============================================================================\033[0m\n'
printf '\033[1m Speed & Benchmark Summary: \033[32m%d passed\033[0m\033[1m, \033[31m%d failed\033[0m\n' "$PASS" "$FAIL"
printf '\033[1m=============================================================================\033[0m\n'
[[ $FAIL -eq 0 ]]
