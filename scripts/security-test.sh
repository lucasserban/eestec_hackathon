#!/usr/bin/env bash
# =============================================================================
# FileGrid PPC — Live Security Verification Suite
#   ./scripts/security-test.sh            (run after ./start.sh)
#
# Validates all security controls required by the FileGrid PPC specification:
#   1. Transport & Gateway Security (HTTPS, TLS 1.2/1.3, HTTP->HTTPS redirect, HSTS, X-Trace-Id)
#   2. Authentication & JWT Integrity (401 on missing/bad credentials, HS256 signature tamper rejection)
#   3. Device API-Key Scoping (INGEST role can only submit readings/faults; blocked from PII & admin APIs)
#   4. Role-Based Access Control (FIELD vs DISPATCH vs ADMIN privilege boundaries)
#   5. Single-File Download Ticket Scoping (?access_token= rejected on non-content & other-file URLs)
#   6. PII Protection at Rest (CONNECTION_DOCS mandatory AES-256-GCM encryption + policy guardrail)
#   7. Cryptographic Tamper Detection, Quarantine & Append-Only Audit Hash Chain
#   8. Network Isolation & Repository Secret Hygiene (no host ports on storages, no secrets in Git)
# =============================================================================
set -uo pipefail
cd "$(dirname "$0")/.."
source scripts/lib-runtime.sh
[[ -f .env ]] || { echo "Run ./start.sh first (.env missing)"; exit 1; }
set -a; source .env; set +a

BASE="https://localhost:${HTTPS_PORT:-443}"
HTTP_BASE="http://localhost:${HTTP_PORT:-80}"
TLS=(-k); [[ -f filegrid-ca.crt ]] && TLS=(--cacert filegrid-ca.crt --ssl-no-revoke)   # no OCSP/CRL for a local CA (Windows schannel insists)
TMP="$(mktemp -d)"
PASS=0; FAIL=0

FIELD_USER="sec_field_$RANDOM"
DISP_USER="sec_dispatch_$RANDOM"
TEST_PASS="SecTest#2026!ppc"
ADMIN_TOKEN=""

cleanup() {
  if [[ -n "$ADMIN_TOKEN" ]]; then
    curl -sS "${TLS[@]}" -X DELETE -H "Authorization: Bearer $ADMIN_TOKEN" "$BASE/api/v1/users/$FIELD_USER" >/dev/null 2>&1 || true
    curl -sS "${TLS[@]}" -X DELETE -H "Authorization: Bearer $ADMIN_TOKEN" "$BASE/api/v1/users/$DISP_USER"  >/dev/null 2>&1 || true
  fi
  rm -rf "$TMP"
}
trap cleanup EXIT

ok()   { printf '  \033[32mPASS\033[0m %s\n' "$*"; PASS=$((PASS+1)); }
bad()  { printf '  \033[31mFAIL\033[0m %s\n' "$*"; FAIL=$((FAIL+1)); }
step() { printf '\n\033[1;36m%s\033[0m\n' "$*"; }
jget() { grep -o "\"$1\":\"\?[^,\"}]*" | head -1 | sed -E "s/\"$1\":\"?//"; }
sha()  { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
code() { curl -sS "${TLS[@]}" -o "$TMP/body" -w '%{http_code}' "$@"; }
api()  { curl -sS "${TLS[@]}" -H "Authorization: Bearer $ADMIN_TOKEN" "$@"; }

printf '\033[1m=============================================================================\033[0m\n'
printf '\033[1m FileGrid PPC — Live Security Verification Suite                             \033[0m\n'
printf '\033[1m Target: %s\033[0m\n' "$BASE"
printf '\033[1m=============================================================================\033[0m\n'

# -----------------------------------------------------------------------------
step "1. Transport Layer & Gateway Hardening (TLS, Redirect, Security Headers)"
# -----------------------------------------------------------------------------
redir_code="$(curl -sS -4 -o /dev/null -w '%{http_code}' "http://127.0.0.1:${HTTP_PORT:-80}/api/v1/health" 2>/dev/null || true)"
[[ "$redir_code" =~ ^30[18]$ ]] || redir_code="$(curl -sS -o /dev/null -w '%{http_code}' "$HTTP_BASE/api/v1/health" 2>/dev/null || true)"
[[ "$redir_code" =~ ^30[18]$ ]] || redir_code="$(rt_exec gateway sh -c 'wget -S --spider http://127.0.0.1:80/api/v1/health 2>&1' 2>/dev/null | awk '/HTTP\// {print $2}' | head -1)"
[[ "$redir_code" =~ ^30[18]$ ]] && ok "Plain HTTP port (${HTTP_PORT:-80}) redirects to HTTPS ($redir_code)" || bad "Plain HTTP not redirected ($redir_code)"

[[ "$(code "$BASE/actuator/prometheus")" == 404 ]] && ok "Internal /actuator endpoints blocked at external HTTPS gateway (404)" || bad "/actuator exposed externally"

curl -sS "${TLS[@]}" -D "$TMP/headers" -o "$TMP/health" "$BASE/api/v1/health"
grep -qi "Strict-Transport-Security" "$TMP/headers" && ok "HSTS header (Strict-Transport-Security) enforced on HTTPS gateway" || bad "Missing HSTS header"
grep -qi "X-Content-Type-Options: nosniff" "$TMP/headers" && ok "X-Content-Type-Options: nosniff enforced" || bad "Missing X-Content-Type-Options header"
grep -qi "X-Trace-Id:" "$TMP/headers" && ok "X-Trace-Id correlation header attached to responses" || bad "Missing X-Trace-Id header"

custom_trace="sec-trace-$RANDOM"
 echoed_trace="$(curl -sS "${TLS[@]}" -D - -o /dev/null -H "X-Trace-Id: $custom_trace" "$BASE/api/v1/health" | tr -d '\r' | grep -i '^X-Trace-Id:' | awk '{print $2}')"
[[ "$echoed_trace" == "$custom_trace" ]] && ok "Incoming X-Trace-Id propagated end-to-end ($echoed_trace)" || bad "X-Trace-Id propagation failed ($echoed_trace)"

# -----------------------------------------------------------------------------
step "2. Authentication & JWT Cryptographic Integrity (HS256)"
# -----------------------------------------------------------------------------
[[ "$(code "$BASE/api/v1/files")" == 401 ]] && ok "Unauthenticated request to /api/v1/files rejected (401 Unauthorized)" || bad "Unauthenticated request allowed"
[[ "$(code "$BASE/api/v1/policies")" == 401 ]] && ok "Unauthenticated request to /api/v1/policies rejected (401 Unauthorized)" || bad "Unauthenticated policies allowed"

bad_login="$(code -H 'Content-Type: application/json' -d "{\"username\":\"$FILEGRID_ADMIN_USER\",\"password\":\"wrong-password-123\"}" "$BASE/api/v1/auth/login")"
[[ "$bad_login" == 401 ]] && ok "Wrong password rejected on /api/v1/auth/login (401)" || bad "Wrong password returned $bad_login"

ADMIN_TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$FILEGRID_ADMIN_USER\",\"password\":\"$FILEGRID_ADMIN_PASSWORD\"}" "$BASE/api/v1/auth/login" | jget token)"
[[ -n "$ADMIN_TOKEN" ]] && ok "Valid admin login issues signed HS256 JWT" || { bad "Admin login failed"; exit 1; }

# Tamper with the JWT payload (middle segment) while keeping header & signature
jwt_header="$(echo "$ADMIN_TOKEN" | cut -d. -f1)"
jwt_sig="$(echo "$ADMIN_TOKEN" | cut -d. -f3)"
forged_payload="$(printf '{"sub":"attacker","roles":["ADMIN"],"exp":4102444800}' | base64 | tr '+/' '-_' | tr -d '=\n')"
forged_jwt="${jwt_header}.${forged_payload}.${jwt_sig}"
[[ "$(code -H "Authorization: Bearer $forged_jwt" "$BASE/api/v1/auth/me")" == 401 ]] \
  && ok "Tampered JWT payload rejected (401 — HMAC-SHA256 signature verification intact)" \
  || bad "Tampered JWT was accepted!"

[[ "$(code -H "Authorization: Bearer ${ADMIN_TOKEN}corrupt" "$BASE/api/v1/auth/me")" == 401 ]] \
  && ok "Corrupted JWT signature rejected (401)" \
  || bad "Corrupted JWT signature accepted!"

# -----------------------------------------------------------------------------
step "3. Device API-Key Scoping (Least Privilege for Smart Meters / Field Gateways)"
# -----------------------------------------------------------------------------
TS="$(date -u +%Y-%m-%dT%H:%M:%S.%6NZ)"
READING="{\"meterId\":\"RO-SEC-$RANDOM\",\"region\":\"Muntenia\",\"timestamp\":\"$TS\",\"kwh\":0.71,\"voltage\":230.4}"

[[ "$(code -H 'X-API-Key: invalid_key_value' -H 'Content-Type: application/json' -d "$READING" "$BASE/api/v1/meter-readings")" == 401 ]] \
  && ok "Invalid X-API-Key rejected on meter ingestion (401 INVALID_API_KEY)" \
  || bad "Invalid X-API-Key not rejected"

[[ "$(code -H "X-API-Key: $FILEGRID_API_KEY" -H 'Content-Type: application/json' -d "$READING" "$BASE/api/v1/meter-readings")" == 201 ]] \
  && ok "Valid X-API-Key permitted to ingest METER_READINGS (201 Created)" \
  || bad "Valid X-API-Key failed meter ingestion"

printf 'small-pii-doc' > "$TMP/pii.pdf"
[[ "$(code -H "X-API-Key: $FILEGRID_API_KEY" -F category=CONNECTION_DOCS -F region=Muntenia -F "file=@$TMP/pii.pdf" "$BASE/api/v1/files")" == 403 ]] \
  && ok "Device X-API-Key FORBIDDEN from uploading CONNECTION_DOCS PII (403)" \
  || bad "Device X-API-Key was allowed to upload CONNECTION_DOCS"

for restricted in "/api/v1/files" "/api/v1/policies" "/api/v1/users" "/api/v1/alerts" "/api/v1/audit"; do
  [[ "$(code -H "X-API-Key: $FILEGRID_API_KEY" "$BASE$restricted")" == 403 ]] \
    && ok "Device X-API-Key FORBIDDEN from $restricted (403)" \
    || bad "Device X-API-Key allowed on $restricted"
done

# -----------------------------------------------------------------------------
step "4. Role-Based Access Control (FIELD vs DISPATCH vs ADMIN)"
# -----------------------------------------------------------------------------
c_field="$(code -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$FIELD_USER\",\"password\":\"$TEST_PASS\",\"role\":\"FIELD\"}" "$BASE/api/v1/users")"
c_disp="$(code -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$DISP_USER\",\"password\":\"$TEST_PASS\",\"role\":\"DISPATCH\"}" "$BASE/api/v1/users")"
[[ "$c_field" == 201 && "$c_disp" == 201 ]] && ok "Provisioned ephemeral FIELD ($FIELD_USER) and DISPATCH ($DISP_USER) test accounts" || bad "User provisioning failed ($c_field / $c_disp)"

FIELD_TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$FIELD_USER\",\"password\":\"$TEST_PASS\"}" "$BASE/api/v1/auth/login" | jget token)"
DISP_TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$DISP_USER\",\"password\":\"$TEST_PASS\"}" "$BASE/api/v1/auth/login" | jget token)"

# FIELD permissions check
printf 'fault-oscillography-payload' > "$TMP/fault_small.dat"
[[ "$(code -H "Authorization: Bearer $FIELD_TOKEN" -F category=FAULT_RECORDS -F region=Banat -F severity=MEDIUM -F "file=@$TMP/fault_small.dat" "$BASE/api/v1/files")" == 201 ]] \
  && ok "FIELD user can upload FAULT_RECORDS (201)" \
  || bad "FIELD user could not upload FAULT_RECORDS"

[[ "$(code -H "Authorization: Bearer $FIELD_TOKEN" -F category=CONNECTION_DOCS -F region=Banat -F "file=@$TMP/pii.pdf" "$BASE/api/v1/files")" == 403 ]] \
  && ok "FIELD user FORBIDDEN from uploading CONNECTION_DOCS personal data (403)" \
  || bad "FIELD user was able to upload CONNECTION_DOCS"

for path in "/api/v1/alerts" "/api/v1/metrics/summary" "/api/v1/analytics/summary" "/api/v1/policies" "/api/v1/users" "/api/v1/chaos/storage"; do
  [[ "$(code -H "Authorization: Bearer $FIELD_TOKEN" "$BASE$path")" == 403 ]] \
    && ok "FIELD user FORBIDDEN from $path (403)" \
    || bad "FIELD user accessed $path"
done

# DISPATCH permissions check
[[ "$(code -H "Authorization: Bearer $DISP_TOKEN" -F category=CONNECTION_DOCS -F region=Muntenia -F "file=@$TMP/pii.pdf" "$BASE/api/v1/files")" == 201 ]] \
  && ok "DISPATCH user permitted to upload CONNECTION_DOCS (201)" \
  || bad "DISPATCH user could not upload CONNECTION_DOCS"
PII_ID="$(jget id < "$TMP/body")"

[[ "$(code -H "Authorization: Bearer $DISP_TOKEN" "$BASE/api/v1/alerts")" == 200 ]] \
  && ok "DISPATCH user permitted to access Business Alerts (/api/v1/alerts -> 200)" \
  || bad "DISPATCH user denied /api/v1/alerts"

[[ "$(code -H "Authorization: Bearer $DISP_TOKEN" "$BASE/api/v1/alerts/assignees")" == 200 ]] \
  && ok "DISPATCH user permitted to fetch intervention roster (/api/v1/alerts/assignees -> 200)" \
  || bad "DISPATCH user denied /api/v1/alerts/assignees"

[[ "$(code -H "Authorization: Bearer $DISP_TOKEN" "$BASE/api/v1/analytics/summary")" == 200 ]] \
  && ok "DISPATCH user permitted to view Grid Intelligence (/api/v1/analytics/summary -> 200)" \
  || bad "DISPATCH user denied /api/v1/analytics/summary"

for admin_only in "/api/v1/policies" "/api/v1/users" "/api/v1/chaos/storage" "/api/v1/simulator/status" "/api/v1/audit"; do
  [[ "$(code -H "Authorization: Bearer $DISP_TOKEN" "$BASE$admin_only")" == 403 ]] \
    && ok "DISPATCH user FORBIDDEN from admin endpoint $admin_only (403)" \
    || bad "DISPATCH user accessed $admin_only"
done

# Verify disabling an account revokes login immediately
api -X PUT -H 'Content-Type: application/json' -d '{"enabled":false}' "$BASE/api/v1/users/$FIELD_USER/enabled" >/dev/null
[[ "$(code -H 'Content-Type: application/json' -d "{\"username\":\"$FIELD_USER\",\"password\":\"$TEST_PASS\"}" "$BASE/api/v1/auth/login")" == 401 ]] \
  && ok "Disabled user account ($FIELD_USER) immediately blocked from logging in (401)" \
  || bad "Disabled user could still log in"

# Default accounts created at startup (passwords generated by start.sh into .env)
if [[ -n "${DENIS_PASSWORD:-}" && -n "${LUCAS_PASSWORD:-}" ]]; then
  users_json="$(curl -sS "${TLS[@]}" -H "Authorization: Bearer $ADMIN_TOKEN" "$BASE/api/v1/users")"
  [[ "$users_json" =~ \"username\":\"denis\"[^}]*\"role\":\"FIELD\" ]] \
    && ok "Default user denis exists with role FIELD" || bad "Default user denis missing or wrong role"
  [[ "$users_json" =~ \"username\":\"lucas\"[^}]*\"role\":\"DISPATCH\" ]] \
    && ok "Default user lucas exists with role DISPATCH" || bad "Default user lucas missing or wrong role"
  DENIS_TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
    -d "{\"username\":\"denis\",\"password\":\"$DENIS_PASSWORD\"}" "$BASE/api/v1/auth/login" | jget token)"
  LUCAS_TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
    -d "{\"username\":\"lucas\",\"password\":\"$LUCAS_PASSWORD\"}" "$BASE/api/v1/auth/login" | jget token)"
  [[ -n "$DENIS_TOKEN" && -n "$LUCAS_TOKEN" ]] && ok "denis and lucas can log in with the generated passwords from .env" || bad "default user login failed"
  [[ "$(code -H 'Content-Type: application/json' -d '{"username":"denis","password":"denisdenis"}' "$BASE/api/v1/auth/login")" == 401 ]] \
    && ok "denis rejects a guessable password (401)" || bad "denis accepted a guessable password"
  [[ "$(code -H "Authorization: Bearer $DENIS_TOKEN" "$BASE/api/v1/alerts")" == 403 ]] \
    && ok "denis (FIELD) is forbidden from /api/v1/alerts (403)" || bad "denis could read alerts"
  [[ "$(code -H "Authorization: Bearer $LUCAS_TOKEN" "$BASE/api/v1/alerts")" == 200 ]] \
    && ok "lucas (DISPATCH) can read /api/v1/alerts (200)" || bad "lucas denied /api/v1/alerts"
  [[ "$(code -H "Authorization: Bearer $LUCAS_TOKEN" "$BASE/api/v1/users")" == 403 ]] \
    && ok "lucas (DISPATCH) is forbidden from /api/v1/users (403)" || bad "lucas could list users"
else
  bad "DENIS_PASSWORD / LUCAS_PASSWORD missing from .env: run ./start.sh so the default users are generated"
fi


# -----------------------------------------------------------------------------
step "5. Single-File Download Ticket Scoping"
# -----------------------------------------------------------------------------
ticket_resp="$(api -X POST "$BASE/api/v1/files/$PII_ID/download-ticket")"
ticket_url="$(echo "$ticket_resp" | jget url)"
ticket_tok="${ticket_url#*access_token=}"
ticket_tok="${ticket_tok%%&*}"

[[ "$(code "$BASE$ticket_url")" == 200 ]] \
  && ok "Scoped 2-minute download ticket grants GET on target file content (200)" \
  || bad "Download ticket failed on target file"

[[ "$(code "$BASE/api/v1/policies?access_token=$ticket_tok")" == 401 ]] \
  && ok "Query param ?access_token= rejected on non-content endpoint /api/v1/policies (401)" \
  || bad "?access_token= accepted on /api/v1/policies"

[[ "$(code -H "Authorization: Bearer $ticket_tok" "$BASE/api/v1/files")" == 403 ]] \
  && ok "Download ticket token used as Bearer header rejected on /api/v1/files (403)" \
  || bad "Download ticket token allowed on /api/v1/files"

other_id="00000000-0000-0000-0000-000000000000"
[[ "$(code "$BASE/api/v1/files/$other_id/content?access_token=$ticket_tok")" == 403 ]] \
  && ok "Download ticket scoped to $PII_ID rejected for any other file ID (403 TICKET_SCOPE)" \
  || bad "Download ticket worked on another file ID"

# -----------------------------------------------------------------------------
step "6. PII Encryption at Rest (AES-256-GCM) & Policy Guardrails"
# -----------------------------------------------------------------------------
SECRET_PII="CNP:1900101123456|Nume:Popescu Ion|Adresa:Str. Energiei 42 Bucuresti|POD:RO001E123456789"
printf '%s\n' "$SECRET_PII" > "$TMP/contract_pii.txt"
pii_upload="$(api -F category=CONNECTION_DOCS -F region=Muntenia -F "file=@$TMP/contract_pii.txt" "$BASE/api/v1/files")"
enc_id="$(echo "$pii_upload" | jget id)"
enc_flag="$(echo "$pii_upload" | jget encrypted)"
orig_sha="$(echo "$pii_upload" | jget originalSha256)"
stored_sha="$(echo "$pii_upload" | jget storedSha256)"

[[ "$enc_flag" == true ]] \
  && ok "CONNECTION_DOCS automatically encrypted at rest (encrypted=true, AES-256-GCM)" \
  || bad "CONNECTION_DOCS not marked encrypted"

[[ -n "$orig_sha" && -n "$stored_sha" && "$orig_sha" != "$stored_sha" ]] \
  && ok "Ciphertext SHA-256 (${stored_sha:0:12}…) differs from plaintext SHA-256 (${orig_sha:0:12}…) — plaintext never written to storage" \
  || bad "storedSha256 equals originalSha256 ($orig_sha vs $stored_sha)"

# Verify policy guardrail: attempting to disable encryption on CONNECTION_DOCS must fail with 400
disable_enc="$(code -H "Authorization: Bearer $ADMIN_TOKEN" -X PUT -H 'Content-Type: application/json' \
  -d '{"encryptionRequired":false}' "$BASE/api/v1/policies/CONNECTION_DOCS")"
[[ "$disable_enc" == 400 ]] \
  && ok "Policy guardrail enforced: disabling encryption on CONNECTION_DOCS rejected (400 PII_REQUIRES_ENCRYPTION)" \
  || bad "Disabling encryption on CONNECTION_DOCS returned $disable_enc"

# Verify primary == fallback guardrail
same_storage="$(code -H "Authorization: Bearer $ADMIN_TOKEN" -X PUT -H 'Content-Type: application/json' \
  -d '{"primaryStorage":"S3","fallbackStorage":"S3"}' "$BASE/api/v1/policies/FAULT_RECORDS")"
[[ "$same_storage" == 400 ]] \
  && ok "Policy guardrail enforced: identical primary & fallback storage rejected (400 INVALID_POLICY)" \
  || bad "Identical primary & fallback storage accepted ($same_storage)"

# -----------------------------------------------------------------------------
step "7. Storage Tamper Detection, Quarantine & Audit Hash Chain"
# -----------------------------------------------------------------------------
api -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/api/v1/chaos/tamper/$enc_id" >/dev/null
verify_res="$(api "$BASE/api/v1/files/$enc_id/verify")"
[[ "$(echo "$verify_res" | jget valid)" == false ]] \
  && ok "Direct byte tampering in storage detected by /verify (status=CORRUPTED)" \
  || bad "Tampering was not detected by /verify"

t_corrupt="$(api -X POST "$BASE/api/v1/files/$enc_id/download-ticket" | jget url)"
[[ "$(code "$BASE$t_corrupt")" == 409 ]] \
  && ok "Quarantine enforced: download of tampered/corrupted file refused (409 Conflict)" \
  || bad "Tampered file was served to client!"

chain_res="$(api "$BASE/api/v1/audit/verify-chain")"
entries_checked="$(echo "$chain_res" | grep -o '"entriesChecked":[0-9]*' | cut -d: -f2)"
[[ "$(echo "$chain_res" | jget valid)" == true ]] \
  && ok "Append-only SHA-256 audit hash chain verified intact (entriesChecked=${entries_checked:-0})" \
  || bad "Audit hash chain verification failed: $chain_res"

# -----------------------------------------------------------------------------
step "8. Network Isolation & Repository Secret Hygiene"
# -----------------------------------------------------------------------------
if command -v git >/dev/null 2>&1 && git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  tracked_env="$(git ls-files .env)"
  [[ -z "$tracked_env" ]] && ok ".env secrets file is untracked by Git (.gitignore enforced)" || bad ".env is tracked in Git!"
fi

# Which ports can an outside client reach? Only the gateway may be reachable.
tcp_open() { ( exec 3<>"/dev/tcp/127.0.0.1/$1" ) 2>/dev/null; }
host_exposed=0
for p in 5432 9000 9001 21 8080 8090 8095 9090 3000; do
  if tcp_open "$p"; then host_exposed=$((host_exposed+1)); bad "internal port $p is reachable from the host"; fi
done
[[ "$host_exposed" -eq 0 ]] && ok "No internal service port (postgres, minio, ftp, api, simulator, prometheus, grafana) is reachable from the host"

case "$RT" in
  k8s)
    exposed="$(kn get svc -o jsonpath='{range .items[*]}{.metadata.name}={.spec.type}{"\n"}{end}' | grep -v -E '^gateway=LoadBalancer$' | grep -v -E '=ClusterIP$' || true)"
    [[ -z "$exposed" ]] && ok "Kubernetes: only the gateway Service is externally exposed; every other Service is cluster-internal" \
      || bad "Kubernetes: Services exposed outside the cluster: $exposed"
    npol="$(kn get networkpolicy -o name 2>/dev/null | wc -l | tr -d ' ')"
    [[ "$npol" -ge 2 ]] && ok "Kubernetes: $npol NetworkPolicies active (storage backends only accept the API)" \
      || bad "Kubernetes: NetworkPolicies missing ($npol found)"
    ;;
  compose)
    exposed_backends=0
    for svc in postgres blobstore-db minio ftp-server simulator; do
      [[ -n "$(docker compose port "$svc" 1 2>/dev/null || true)" ]] && exposed_backends=$((exposed_backends+1))
    done
    [[ "$exposed_backends" -eq 0 ]] \
      && ok "Compose: internal services (postgres, blobstore-db, minio, ftp-server, simulator) publish zero host ports" \
      || bad "Compose: $exposed_backends internal service(s) expose host ports"
    ;;
  *) bad "No running FileGrid stack found (neither the k3d cluster nor Docker Compose): cannot verify network isolation" ;;
esac

printf '\n\033[1m=============================================================================\033[0m\n'
printf '\033[1m Security Suite Summary: \033[32m%d passed\033[0m\033[1m, \033[31m%d failed\033[0m\n' "$PASS" "$FAIL"
printf '\033[1m=============================================================================\033[0m\n'
[[ $FAIL -eq 0 ]]
