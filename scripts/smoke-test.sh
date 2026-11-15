#!/usr/bin/env bash
# =============================================================================
# FileGrid PPC — end-to-end smoke test against the running stack.
#   ./scripts/smoke-test.sh            (after ./start.sh)
# Needs: bash, curl, sha256sum|shasum, head, sed. Talks only to the HTTPS gateway.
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

ok()   { printf '  \033[32mPASS\033[0m %s\n' "$*"; PASS=$((PASS+1)); }
bad()  { printf '  \033[31mFAIL\033[0m %s\n' "$*"; FAIL=$((FAIL+1)); }
step() { printf '\n\033[1m%s\033[0m\n' "$*"; }
jget() { grep -o "\"$1\":\"\?[^,\"}]*" | head -1 | sed -E "s/\"$1\":\"?//"; }   # first occurrence of a JSON key
sha()  { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
api()  { curl -sS "${TLS[@]}" -H "Authorization: Bearer $TOKEN" "$@"; }
code() { curl -sS "${TLS[@]}" -o "$TMP/body" -w '%{http_code}' "$@"; }

step "1. Gateway, TLS and authentication"
[[ "$(code "$BASE/api/v1/health")" == 200 ]] && ok "HTTPS gateway → API healthy" || bad "health endpoint"
[[ "$(code "$BASE/api/v1/files")" == 401 ]] && ok "unauthenticated API call rejected (401)" || bad "API not protected"
TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$FILEGRID_ADMIN_USER\",\"password\":\"$FILEGRID_ADMIN_PASSWORD\"}" "$BASE/api/v1/auth/login" | jget token)"
[[ -n "$TOKEN" ]] && ok "admin login → JWT" || { bad "login failed"; exit 1; }
http_redir="$(code "http://127.0.0.1:${HTTP_PORT:-80}/api/v1/health")"
[[ "$http_redir" =~ ^30[18]$ ]] || http_redir="$(code "http://localhost:${HTTP_PORT:-80}/api/v1/health")"
[[ "$http_redir" =~ ^30[18]$ ]] || http_redir="$(rt_exec gateway sh -c 'wget -S --spider http://127.0.0.1:80/api/v1/health 2>&1' 2>/dev/null | awk '/HTTP\// {print $2}' | head -1)"
[[ "$http_redir" =~ ^30[18]$ ]] && ok "plain HTTP redirected to HTTPS ($http_redir)" || bad "HTTP not redirected ($http_redir)"

step "2. Meter readings: idempotent ingestion (zero duplication)"
TS="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
READING="{\"meterId\":\"RO-SMK-$RANDOM\",\"region\":\"Dobrogea\",\"timestamp\":\"$TS\",\"kwh\":0.42,\"voltage\":201.3,\"anomalyFlag\":true,\"anomalyReason\":\"VOLTAGE_SAG\"}"
c1="$(code -H "X-API-Key: $FILEGRID_API_KEY" -H 'Content-Type: application/json' -d "$READING" "$BASE/api/v1/meter-readings")"
id1="$(jget fileId < "$TMP/body")"
c2="$(code -H "X-API-Key: $FILEGRID_API_KEY" -H 'Content-Type: application/json' -d "$READING" "$BASE/api/v1/meter-readings")"
id2="$(jget fileId < "$TMP/body")"; dup="$(jget duplicate < "$TMP/body")"
[[ "$c1" == 201 ]] && ok "first submission stored (201)" || bad "first submission returned $c1"
[[ "$c2" == 200 && "$dup" == true && "$id1" == "$id2" ]] && ok "retry recognised as duplicate, same receipt $id1" || bad "duplicate handling ($c2 dup=$dup)"
[[ "$(code -H 'X-API-Key: wrong' -H 'Content-Type: application/json' -d "$READING" "$BASE/api/v1/meter-readings")" == 401 ]] && ok "wrong device API key rejected" || bad "API key not enforced"

step "3. Fault record upload + integrity verification"
head -c 1500000 /dev/urandom > "$TMP/fault.dat"
FAULT="$(curl -sS "${TLS[@]}" -H "X-API-Key: $FILEGRID_API_KEY" -F category=FAULT_RECORDS -F region=Banat -F severity=HIGH \
  -F "file=@$TMP/fault.dat" "$BASE/api/v1/files")"
FID="$(echo "$FAULT" | jget id)"; FSHA="$(echo "$FAULT" | jget originalSha256)"
[[ -n "$FID" && "$FSHA" == "$(sha "$TMP/fault.dat")" ]] && ok "fault stored on $(echo "$FAULT" | jget storageBackend), SHA-256 matches local file" || bad "fault upload: $FAULT"
[[ "$(api "$BASE/api/v1/files/$FID/verify" | jget valid)" == true ]] && ok "verify: stored bytes intact" || bad "verify failed"

step "4. Connection document: resumable chunked upload, encrypted at rest"
head -c 7000000 /dev/urandom > "$TMP/doc.pdf"; SIZE=$(wc -c < "$TMP/doc.pdf" | tr -d ' ')
INIT="$(api -H 'Content-Type: application/json' -d "{\"category\":\"CONNECTION_DOCS\",\"fileName\":\"cerere.pdf\",\"contentType\":\"application/pdf\",\"totalSize\":$SIZE,\"region\":\"Muntenia\"}" "$BASE/api/v1/uploads/init")"
UID_="$(echo "$INIT" | jget uploadId)"; CS="$(echo "$INIT" | jget chunkSize)"; N="$(echo "$INIT" | jget totalChunks)"
for ((i=0; i<N; i++)); do
  dd if="$TMP/doc.pdf" of="$TMP/chunk" bs="$CS" skip="$i" count=1 2>/dev/null
  # send chunk 0 twice to prove re-sends are idempotent
  for rep in 1 $([[ $i -eq 0 ]] && echo 2); do
    api -X PATCH -H 'Content-Type: application/octet-stream' -H "X-Chunk-Sha256: $(sha "$TMP/chunk")" \
      --data-binary "@$TMP/chunk" "$BASE/api/v1/uploads/$UID_/chunk?index=$i" > /dev/null
  done
done
BADC="$(code -H "Authorization: Bearer $TOKEN" -X PATCH -H 'Content-Type: application/octet-stream' -H 'X-Chunk-Sha256: 0000' --data-binary "@$TMP/chunk" "$BASE/api/v1/uploads/$UID_/chunk?index=$((N-1))")"
[[ "$BADC" == 422 ]] && ok "chunk with wrong checksum rejected (422) — corrupted transfers never stored" || bad "checksum not enforced ($BADC)"
api -X PATCH -H 'Content-Type: application/octet-stream' -H "X-Chunk-Sha256: $(sha "$TMP/chunk")" --data-binary "@$TMP/chunk" "$BASE/api/v1/uploads/$UID_/chunk?index=$((N-1))" > /dev/null
DONE="$(api -X POST "$BASE/api/v1/uploads/$UID_/complete")"
DID="$(echo "$DONE" | jget id)"
[[ "$(echo "$DONE" | jget encrypted)" == true ]] && ok "$N chunks assembled, stored encrypted ($(echo "$DONE" | jget storageBackend))" || bad "complete: $DONE"
T="$(api -X POST "$BASE/api/v1/files/$DID/download-ticket" | jget url)"
curl -sS "${TLS[@]}" -o "$TMP/back.pdf" "$BASE$T"
[[ "$(sha "$TMP/back.pdf")" == "$(sha "$TMP/doc.pdf")" ]] && ok "download decrypts to a byte-identical file" || bad "downloaded file differs"
AUD="$(api "$BASE/api/v1/files/$DID/audit")"
[[ "$AUD" == *UPLOAD* && "$AUD" == *DOWNLOAD* ]] && ok "UPLOAD and DOWNLOAD written to the audit trail" || bad "audit trail incomplete"

step "5. Tamper detection (byte flipped directly in storage)"
api -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/api/v1/chaos/tamper/$FID" > /dev/null
V="$(api "$BASE/api/v1/files/$FID/verify")"
[[ "$(echo "$V" | jget valid)" == false ]] && ok "verify detects corruption: $(echo "$V" | jget verdict | cut -c1-60)…" || bad "tampering not detected"
T="$(api -X POST "$BASE/api/v1/files/$FID/download-ticket" | jget url)"
[[ "$(code "$BASE$T")" == 409 ]] && ok "download of the corrupted file refused (409)" || bad "corrupted file was served"

step "6. Live policy change + failover"
ORIG="$(api "$BASE/api/v1/policies/FAULT_RECORDS")"; OP="$(echo "$ORIG" | jget primaryStorage)"; OF="$(echo "$ORIG" | jget fallbackStorage)"
api -X PUT -H 'Content-Type: application/json' -d '{"primaryStorage":"FTP","fallbackStorage":"DB"}' "$BASE/api/v1/policies/FAULT_RECORDS" > /dev/null
sleep 3   # every API replica caches routing policies for up to 2 s
R="$(curl -sS "${TLS[@]}" -H "X-API-Key: $FILEGRID_API_KEY" -F category=FAULT_RECORDS -F region=Muntenia -F severity=LOW -F "file=@$TMP/chunk" "$BASE/api/v1/files")"
[[ "$(echo "$R" | jget storageBackend)" == FTP ]] && ok "policy switched to FTP without restart — new file stored on FTP" || bad "policy change not applied: $R"
api -X PUT -H 'Content-Type: application/json' -d '{"down":true}' "$BASE/api/v1/chaos/storage/FTP" > /dev/null; sleep 3
R="$(curl -sS "${TLS[@]}" -H "X-API-Key: $FILEGRID_API_KEY" -F category=FAULT_RECORDS -F region=Muntenia -F severity=LOW -F "file=@$TMP/chunk" "$BASE/api/v1/files")"
[[ "$(echo "$R" | jget failover)" == true && "$(echo "$R" | jget storageBackend)" == DB ]] && ok "FTP down → automatic failover to DB, location recorded" || bad "failover: $R"
api -X PUT -H 'Content-Type: application/json' -d '{"down":false}' "$BASE/api/v1/chaos/storage/FTP" > /dev/null
api -X PUT -H 'Content-Type: application/json' -d "{\"primaryStorage\":\"$OP\",\"fallbackStorage\":\"$OF\"}" "$BASE/api/v1/policies/FAULT_RECORDS" > /dev/null
ok "restored FAULT_RECORDS policy to $OP → $OF"

step "7. Audit chain, alerts, observability"
[[ "$(api "$BASE/api/v1/audit/verify-chain" | jget valid)" == true ]] && ok "audit hash chain intact" || bad "audit chain broken"
[[ "$(api "$BASE/api/v1/alerts?active=true")" == *INTEGRITY_FAILURE* ]] && ok "integrity alert raised" || bad "no integrity alert"
sleep 2
[[ "$(api "$BASE/api/v1/metrics/summary?windowMinutes=15")" == *p95* ]] && ok "latency percentiles available" || bad "metrics summary empty"
TR="$(api "$BASE/api/v1/files/$DID" | jget traceId)"
[[ "$(api "$BASE/api/v1/traces/$TR")" == *STORAGE_WRITE* ]] && ok "trace $TR shows the step-by-step timeline" || bad "trace missing"

printf '\n\033[1m%d passed, %d failed\033[0m\n' "$PASS" "$FAIL"
[[ $FAIL -eq 0 ]]
