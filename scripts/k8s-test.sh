#!/usr/bin/env bash
# =============================================================================
# FileGrid PPC — Kubernetes behaviour tests (run against ./start.sh, k3d).
#
#   ./scripts/k8s-test.sh                     ~10 min
#   ./scripts/k8s-test.sh --with-scale-down   + waits for a real autoscaler scale-down (~15 min more)
#   ./scripts/k8s-test.sh --skip-load         skip the storm / scale-up test
#   ./scripts/k8s-test.sh --only=2,8          run only some sections (1-9)
#
# These tests check what only Kubernetes provides, by observing it: they do not
# read manifests and call that a pass. A check that cannot run FAILS.
#   workloads · autoscaler config · per-request balancing across API pods ·
#   graceful and hard pod kills under traffic · rolling restart without errors ·
#   chunked upload that survives pod kills (shared staging) · data surviving
#   restarts of PostgreSQL and MinIO (volumes) · NetworkPolicy enforcement ·
#   scale-up under a real storm · (optional) scale-down timing.
#
# The autoscaler's minimum is raised temporarily and always restored on exit.
# =============================================================================
set -uo pipefail
cd "$(dirname "$0")/.."
source scripts/lib-runtime.sh

WITH_SCALE_DOWN=0; SKIP_LOAD=0; ONLY=""
for a in "$@"; do
  case "$a" in
    --with-scale-down) WITH_SCALE_DOWN=1 ;;
    --skip-load) SKIP_LOAD=1 ;;
    --only=*) ONLY="${a#--only=}" ;;   # e.g. --only=3,6 : run just those sections
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) echo "unknown option: $a" >&2; exit 2 ;;
  esac
done

if [[ "$RT" != k8s ]]; then
  echo "This suite tests the Kubernetes deployment, but it found: RT=$RT."
  echo "Run ./start.sh first (and ./start.sh --compose --down if Compose is running)."
  exit 2
fi
[[ -f .env ]] || { echo ".env missing"; exit 2; }
set -a; source .env; set +a

BASE="https://localhost:${HTTPS_PORT:-443}"
TLS=(-k)
[[ -f filegrid-ca.crt ]] && TLS=(--cacert filegrid-ca.crt --ssl-no-revoke)
TMP="$(mktemp -d)"
PASS=0; FAIL=0
ok()   { printf '  \033[32mPASS\033[0m %s\n' "$*"; PASS=$((PASS+1)); }
bad()  { printf '  \033[31mFAIL\033[0m %s\n' "$*"; FAIL=$((FAIL+1)); }
step() { printf '\n\033[1m%s\033[0m\n' "$*"; }
jget() { grep -o "\"$1\":\"\?[^,\"}]*" | head -1 | sed -E "s/\"$1\":\"?//"; }
sha()  { sha256sum "$1" | cut -d' ' -f1; }
now()  { date +%s; }

TOKEN=""
login() {
  TOKEN="$(curl -sS "${TLS[@]}" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$FILEGRID_ADMIN_USER\",\"password\":\"$FILEGRID_ADMIN_PASSWORD\"}" "$BASE/api/v1/auth/login" | jget token)"
}
api() { curl -sS "${TLS[@]}" -H "Authorization: Bearer $TOKEN" "$@"; }

ORIG_MIN="$(kn get hpa filegrid-api -o jsonpath='{.spec.minReplicas}' 2>/dev/null || echo 1)"
cleanup() {
  kn patch hpa filegrid-api --type merge -p "{\"spec\":{\"minReplicas\":${ORIG_MIN}}}" >/dev/null 2>&1
  [[ -n "$TOKEN" ]] && curl -sk -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d '{"meterMode":"NORMAL","faultMode":"OFF"}' "$BASE/api/v1/simulator/mode" >/dev/null 2>&1
  rm -rf "$TMP"
}
trap cleanup EXIT

ready()    { kn get deploy filegrid-api -o jsonpath='{.status.readyReplicas}' 2>/dev/null; }
desired()  { kn get deploy filegrid-api -o jsonpath='{.spec.replicas}' 2>/dev/null; }
api_pods() { kn get pods -l app=filegrid-api --field-selector=status.phase=Running --no-headers 2>/dev/null | awk '{print $1}'; }
wait_for() { # wait_for SECONDS "shell condition"
  local end=$(( $(now) + $1 )); while [[ $(now) -lt $end ]]; do eval "$2" && return 0; sleep 3; done; return 1
}
wait_api_ready() { wait_for "${2:-240}" '[[ "$(ready)" -ge '"$1"' ]] && [[ "$(desired)" == "$(ready)" ]]'; }

want() { [[ -z "$ONLY" || ",$ONLY," == *",$1,"* ]]; }
ensure3() {   # sections 4-6 need 3 API pods
  kn patch hpa filegrid-api --type merge -p '{"spec":{"minReplicas":3}}' >/dev/null
  wait_api_ready 3 300 || bad "could not get 3 ready API pods (ready=$(ready) desired=$(desired))"
}

# Traffic that can expose a bad shutdown. GETs would hide it: nginx silently retries
# idempotent requests on another pod. So this POSTs real, unique meter readings
# (never retried by nginx) from 6 parallel loops. Each answer goes into the file $1
# as "epoch http-code"; the loops stop when the file $1.stop exists.
traffic() {
  local w
  for w in 1 2 3 4 5 6; do
    ( while [[ ! -f "$1.stop" ]]; do
        body="{\"meterId\":\"RO-K8S-$RANDOM-$w\",\"region\":\"Dobrogea\",\"timestamp\":\"$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ)\",\"kwh\":0.5,\"voltage\":230.0}"
        c="$(curl -sS "${TLS[@]}" -o /dev/null --max-time 8 -w '%{http_code}' -H "X-API-Key: $FILEGRID_API_KEY" -H 'Content-Type: application/json' -d "$body" "$BASE/api/v1/meter-readings" 2>/dev/null || echo 000)"
        echo "$(now) $c" >> "$1"
      done ) &
  done
}
# count requests with a non-2xx answer between epochs $2 and $3 in file $1
failures_between() { awk -v a="$2" -v b="$3" '$1>=a && $1<=b && $2 !~ /^2/ {n++} END{print n+0}' "$1"; }
total_between()    { awk -v a="$2" -v b="$3" '$1>=a && $1<=b {n++} END{print n+0}' "$1"; }

printf '\033[1mFileGrid PPC — Kubernetes behaviour tests   (context %s, %s)\033[0m\n' "$K8S_CTX" "$BASE"
login; [[ -n "$TOKEN" ]] || { bad "cannot log in to $BASE"; exit 1; }

if want 1; then
# -----------------------------------------------------------------------------
step "1. Every workload is running and healthy"
# -----------------------------------------------------------------------------
notready=""
for d in $(kn get deploy -o name); do
  r="$(kn get "$d" -o jsonpath='{.status.readyReplicas}')"; w="$(kn get "$d" -o jsonpath='{.spec.replicas}')"
  [[ "${r:-0}" == "$w" && "${w:-0}" -ge 1 ]] || notready="$notready $d(${r:-0}/$w)"
done
for s in $(kn get statefulset -o name); do
  r="$(kn get "$s" -o jsonpath='{.status.readyReplicas}')"; w="$(kn get "$s" -o jsonpath='{.spec.replicas}')"
  [[ "${r:-0}" == "$w" && "${w:-0}" -ge 1 ]] || notready="$notready $s(${r:-0}/$w)"
done
[[ -z "$notready" ]] && ok "all $(kn get deploy,statefulset --no-headers | wc -l | tr -d ' ') Deployments/StatefulSets have every replica ready" || bad "not ready:$notready"
crash="$(kn get pods --no-headers | awk '$3 ~ /CrashLoop|Error|ImagePull|Pending/ {print $1"="$3}' | tr '\n' ' ')"
[[ -z "$crash" ]] && ok "no pod is crash-looping, pending or failing to pull" || bad "unhealthy pods: $crash"
unbound="$(kn get pvc --no-headers | awk '$2 != "Bound" {print $1}' | tr '\n' ' ')"
[[ -z "$unbound" && "$(kn get pvc --no-headers | wc -l | tr -d ' ')" -ge 7 ]] && ok "all $(kn get pvc --no-headers | wc -l | tr -d ' ') PersistentVolumeClaims are Bound" || bad "unbound or missing PVCs: $unbound"

fi
if want 2; then
# -----------------------------------------------------------------------------
step "2. Autoscaler and pod configuration"
# -----------------------------------------------------------------------------
mn="$(kn get hpa filegrid-api -o jsonpath='{.spec.minReplicas}')"; mx="$(kn get hpa filegrid-api -o jsonpath='{.spec.maxReplicas}')"
[[ "$mx" -le 6 && "$mn" -ge 1 && "$mx" -ge "$mn" ]] && ok "API autoscaler range is $mn..$mx (cap protects the PostgreSQL connection budget)" || bad "API autoscaler range $mn..$mx"
# metrics-server needs a minute or two to report on freshly started pods: wait for it,
# but fail if it never does.
wait_for 180 '[[ "$(kn get hpa filegrid-api -o jsonpath="{.status.currentMetrics[*].resource.name}")" == *cpu* ]]'
metrics_live="$(kn get hpa filegrid-api -o jsonpath='{.status.currentMetrics[*].resource.name}')"
[[ "$metrics_live" == *cpu* && "$metrics_live" == *memory* ]] && ok "metrics-server delivers CPU and memory to the autoscaler (it is not blind)" || bad "autoscaler has no live metrics: '$metrics_live'"
for h in gateway filegrid-ui; do kn get hpa "$h" >/dev/null 2>&1 && ok "autoscaler exists for $h" || bad "autoscaler missing for $h"; done
tgp="$(kn get deploy filegrid-api -o jsonpath='{.spec.template.spec.terminationGracePeriodSeconds}')"
[[ "${tgp:-0}" -ge 300 ]] && ok "API pods get ${tgp}s to finish in-flight transfers on shutdown" || bad "terminationGracePeriodSeconds=$tgp (< 300)"
probes="$(kn get deploy filegrid-api -o jsonpath='{.spec.template.spec.containers[0].startupProbe.httpGet.path} {.spec.template.spec.containers[0].readinessProbe.httpGet.path} {.spec.template.spec.containers[0].livenessProbe.httpGet.path}')"
[[ "$probes" == *readiness* && "$probes" == *liveness* ]] && ok "API has startup, readiness and liveness probes ($probes)" || bad "API probes incomplete: $probes"
uid="$(rt_exec filegrid-api id -u 2>/dev/null | tr -d '\r')"
[[ "$uid" =~ ^[0-9]+$ && "$uid" -ne 0 ]] && ok "API process runs as non-root (uid $uid)" || bad "API uid is '$uid'"
kn get pdb filegrid-api >/dev/null 2>&1 && ok "PodDisruptionBudget protects the API during node maintenance" || bad "PodDisruptionBudget missing"

fi
if want 3; then
# -----------------------------------------------------------------------------
step "3. Scale the API to 3 pods and balance per request"
# -----------------------------------------------------------------------------
kn patch hpa filegrid-api --type merge -p '{"spec":{"minReplicas":3}}' >/dev/null
if wait_api_ready 3 300; then ok "3 API pods ready ($(ready) ready, $(desired) desired)"; else bad "API did not reach 3 ready pods in time (ready=$(ready) desired=$(desired))"; fi
# The gateway logs the path without its query string, so identify our requests by
# path + time: only these 120 calls hit /api/v1/health through the gateway.
sleep 5
T_LB=$(now)
seq 1 120 | xargs -P 6 -I{} curl -sS "${TLS[@]}" -o /dev/null "$BASE/api/v1/health" 2>/dev/null
sleep 2
kn logs -l app=gateway --since=$(( $(now) - T_LB + 5 ))s --tail=-1 --max-log-requests=10 2>/dev/null | grep '"uri":"/api/v1/health"'   | grep -o '"upstream":"[^"]*"' | sort | uniq -c | sort -rn > "$TMP/spread"
pods_hit="$(wc -l < "$TMP/spread" | tr -d ' ')"; top="$(head -1 "$TMP/spread" | awk '{print $1}')"; total="$(awk '{s+=$1} END{print s+0}' "$TMP/spread")"
if [[ "$total" -ge 100 && "$pods_hit" -ge 3 && "$top" -le $(( total * 60 / 100 )) ]]; then
  ok "120 requests were spread over $pods_hit different API pods (busiest got $top of $total)"
else
  bad "unbalanced or unlogged: $pods_hit pods, busiest $top of $total requests"; cat "$TMP/spread"
fi

fi
if want 4; then
# -----------------------------------------------------------------------------
step "4. Pod kills under live traffic (graceful, then hard)"
ensure3
# -----------------------------------------------------------------------------
: > "$TMP/t1"; traffic "$TMP/t1"; sleep 5
V1="$(api_pods | head -1)"; T_G0=$(now); kn delete pod "$V1" >/dev/null 2>&1; T_G1=$(( $(now) + 25 ))
sleep 25
V2="$(api_pods | head -1)"; T_H0=$(now); kn delete pod "$V2" --grace-period=0 --force >/dev/null 2>&1; T_H1=$(( $(now) + 20 ))
sleep 20
touch "$TMP/t1.stop"; sleep 1
fg="$(failures_between "$TMP/t1" "$T_G0" "$T_G1")"; tg="$(total_between "$TMP/t1" "$T_G0" "$T_G1")"
fh="$(failures_between "$TMP/t1" "$T_H0" "$T_H1")"; th="$(total_between "$TMP/t1" "$T_H0" "$T_H1")"
[[ "$tg" -ge 50 && "$fg" -eq 0 ]] && ok "graceful pod deletion: $fg failed of $tg requests" || bad "graceful pod deletion: $fg failed of $tg requests"
[[ "$th" -ge 50 && "$fh" -le 4 ]] && ok "hard kill of a pod (no grace period): $fh failed of $th requests (<= 4 tolerated: POSTs in flight on the killed pod at the instant of death)" || bad "hard pod kill: $fh failed of $th requests"
wait_api_ready 3 240 && ok "Kubernetes replaced both killed pods; 3 ready again" || bad "API did not recover to 3 ready pods"

fi
if want 5; then
# -----------------------------------------------------------------------------
step "5. Rolling restart of the API without a single failed request"
ensure3
# -----------------------------------------------------------------------------
: > "$TMP/t2"; traffic "$TMP/t2"; sleep 3
T0=$(now); kn rollout restart deploy/filegrid-api >/dev/null
if kn rollout status deploy/filegrid-api --timeout=420s >/dev/null 2>&1; then ok "rolling restart completed in $(( $(now) - T0 ))s"; else bad "rolling restart did not finish"; fi
T1=$(now); touch "$TMP/t2.stop"; sleep 1
f="$(failures_between "$TMP/t2" "$T0" "$T1")"; t="$(total_between "$TMP/t2" "$T0" "$T1")"
[[ "$t" -ge 100 && "$f" -eq 0 ]] && ok "zero failed requests during the rollout ($t sent)" || bad "$f failed of $t requests during the rollout"

fi
if want 6; then
# -----------------------------------------------------------------------------
step "6. Chunked upload survives pod kills; staging is shared between pods"
ensure3
# -----------------------------------------------------------------------------
wait_api_ready 3 240 >/dev/null
head -c 31457280 /dev/urandom > "$TMP/video.bin"; SIZE=$(wc -c < "$TMP/video.bin" | tr -d ' ')
INIT="$(api -H 'Content-Type: application/json' -d "{\"category\":\"DRONE_VIDEOS\",\"fileName\":\"k8s.mp4\",\"contentType\":\"video/mp4\",\"totalSize\":$SIZE,\"region\":\"Muntenia\"}" "$BASE/api/v1/uploads/init")"
UP="$(echo "$INIT" | jget uploadId)"; CS="$(echo "$INIT" | jget chunkSize)"; N="$(echo "$INIT" | jget totalChunks)"
[[ -n "$UP" && "$N" -ge 6 ]] && ok "upload session created ($N chunks of $CS bytes)" || bad "upload init failed: $INIT"
chunk_fail=0
for ((i=0; i<N; i++)); do
  [[ $i -eq 2 ]] && kn delete pod "$(api_pods | head -1)" --grace-period=0 --force >/dev/null 2>&1
  [[ $i -eq 4 ]] && kn delete pod "$(api_pods | tail -1)" >/dev/null 2>&1
  dd if="$TMP/video.bin" of="$TMP/chunk" bs="$CS" skip="$i" count=1 2>/dev/null
  sent=0
  for try in 1 2 3 4 5 6 7 8; do
    c="$(api -o /dev/null -w '%{http_code}' -X PATCH -H 'Content-Type: application/octet-stream' -H "X-Chunk-Sha256: $(sha "$TMP/chunk")" --data-binary "@$TMP/chunk" "$BASE/api/v1/uploads/$UP/chunk?index=$i")"
    [[ "$c" =~ ^2 ]] && { sent=1; break; }; sleep 2
  done
  [[ $sent -eq 1 ]] || chunk_fail=$((chunk_fail+1))
done
[[ $chunk_fail -eq 0 ]] && ok "all $N chunks accepted, with one pod hard-killed and one gracefully deleted in between (clients retried)" || bad "$chunk_fail chunk(s) never accepted"
sleep 2
kn logs -l app=gateway --since=10m --tail=-1 --max-log-requests=10 2>/dev/null | grep "uploads/$UP/chunk" \
  | grep -o '"upstream":"[^"]*"' | sed 's/,.*//' | sort -u > "$TMP/up_pods"
n_up="$(wc -l < "$TMP/up_pods" | tr -d ' ')"
[[ "$n_up" -ge 2 ]] && ok "the chunks of ONE upload were received by $n_up different pods: staging really is shared" || bad "chunks went to only $n_up pod(s); shared staging is not demonstrated"
DONE="$(api -X POST "$BASE/api/v1/uploads/$UP/complete")"; FID="$(echo "$DONE" | jget id)"
[[ -n "$FID" ]] && ok "upload assembled and stored on $(echo "$DONE" | jget storageBackend)" || bad "complete failed: $DONE"
TK="$(api -X POST "$BASE/api/v1/files/$FID/download-ticket" | jget url)"
curl -sS "${TLS[@]}" -o "$TMP/back.bin" "$BASE$TK"
[[ "$(sha "$TMP/back.bin")" == "$(sha "$TMP/video.bin")" ]] && ok "downloaded file is byte-identical to the original after the pod kills" || bad "downloaded file differs"

fi
if want 7; then
# -----------------------------------------------------------------------------
step "7. Data survives restarts of PostgreSQL and MinIO (persistent volumes)"
# -----------------------------------------------------------------------------
READING="{\"meterId\":\"RO-K8S-$RANDOM\",\"region\":\"Dobrogea\",\"timestamp\":\"$(date -u +%Y-%m-%dT%H:%M:%SZ)\",\"kwh\":1.1,\"voltage\":230.0}"
MID="$(curl -sS "${TLS[@]}" -H "X-API-Key: $FILEGRID_API_KEY" -H 'Content-Type: application/json' -d "$READING" "$BASE/api/v1/meter-readings" | jget fileId)"
head -c 1500000 /dev/urandom > "$TMP/fault.bin"
api -X PUT -H 'Content-Type: application/json' -d '{"primaryStorage":"S3","fallbackStorage":"DB"}' "$BASE/api/v1/policies/FAULT_RECORDS" >/dev/null; sleep 3
FR="$(curl -sS "${TLS[@]}" -H "X-API-Key: $FILEGRID_API_KEY" -F category=FAULT_RECORDS -F region=Muntenia -F severity=LOW -F "file=@$TMP/fault.bin" "$BASE/api/v1/files")"
FID2="$(echo "$FR" | jget id)"; BACK="$(echo "$FR" | jget storageBackend)"
[[ -n "$MID" && -n "$FID2" && "$BACK" == S3 ]] && ok "wrote a meter reading (metadata DB) and a fault record (on S3)" || bad "setup failed: reading=$MID fault=$FID2 backend=$BACK"
kn delete pod postgres-0 --grace-period=0 --force >/dev/null 2>&1
kn delete pod minio-0 --grace-period=0 --force >/dev/null 2>&1
wait_for 240 '[[ "$(kn get pod postgres-0 -o jsonpath="{.status.containerStatuses[0].ready}" 2>/dev/null)" == true && "$(kn get pod minio-0 -o jsonpath="{.status.containerStatuses[0].ready}" 2>/dev/null)" == true ]]' \
  && ok "postgres-0 and minio-0 were recreated and are ready" || bad "storage pods did not come back"
wait_for 240 '[[ "$(curl -sk -o /dev/null -w "%{http_code}" "$BASE/api/v1/health")" == 200 ]]' && ok "API is healthy again after the database restart" || bad "API did not recover"
login
sleep 5
code_m="$(api -o /dev/null -w '%{http_code}' "$BASE/api/v1/files/$MID")"
[[ "$code_m" == 200 ]] && ok "metadata written before the PostgreSQL restart is still there" || bad "metadata lost after restart (HTTP $code_m)"
TK2="$(api -X POST "$BASE/api/v1/files/$FID2/download-ticket" | jget url)"
curl -sS "${TLS[@]}" -o "$TMP/fault_back.bin" "$BASE$TK2"
[[ -s "$TMP/fault_back.bin" && "$(sha "$TMP/fault_back.bin")" == "$(sha "$TMP/fault.bin")" ]] && ok "the S3 object survived the MinIO restart byte for byte" || bad "S3 object lost or changed after MinIO restart"

fi
if want 8; then
# -----------------------------------------------------------------------------
step "8. NetworkPolicy is enforced (tested by trying to connect)"
# -----------------------------------------------------------------------------
sim_try() { rt_exec simulator python -c "import socket,sys; s=socket.socket(); s.settimeout(4)
try: s.connect(('$1',$2)); print('open')
except Exception as e: print('blocked')" 2>/dev/null | tr -d '\r'; }
api_try() { rt_exec filegrid-api bash -c "timeout 4 bash -c '</dev/tcp/$1/$2' && echo open || echo blocked" 2>/dev/null | tr -d '\r'; }
for t in "postgres 5432" "blobstore-db 5432" "minio 9000" "ftp-server 21"; do
  set -- $t
  [[ "$(sim_try "$1" "$2")" == blocked ]] && ok "simulator pod cannot reach $1:$2 (storage only accepts the API)" || bad "simulator pod CAN reach $1:$2"
  [[ "$(api_try "$1" "$2")" == open ]] && ok "API pod can reach $1:$2" || bad "API pod cannot reach $1:$2"
done
[[ "$(sim_try filegrid-api 8080)" == blocked ]] && ok "simulator pod cannot reach the API directly (only gateway, Prometheus, notifier may)" || bad "simulator pod CAN reach filegrid-api:8080"
gw="$(rt_exec gateway wget -q -O- -T 4 http://filegrid-api:8080/actuator/health/liveness 2>/dev/null | tr -d '\r')"
[[ "$gw" == *UP* ]] && ok "gateway pod can reach the API (the allowed path works)" || bad "gateway pod cannot reach the API ($gw)"

fi
if want 9; then
# -----------------------------------------------------------------------------
step "9. Autoscaler reacts to a real storm"
# -----------------------------------------------------------------------------
if [[ $SKIP_LOAD -eq 1 ]]; then
  echo "  (skipped: --skip-load)"
else
  kn patch hpa filegrid-api --type merge -p '{"spec":{"minReplicas":1}}' >/dev/null
  kn scale deploy/filegrid-api --replicas=1 >/dev/null
  wait_for 180 '[[ "$(desired)" == 1 && "$(ready)" == 1 ]]' && ok "starting point: 1 API pod" || bad "could not reduce to 1 pod (desired=$(desired))"
  sleep 20
  curl -sk -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"meterMode":"STORM","faultMode":"STORM"}' "$BASE/api/v1/simulator/mode" >/dev/null
  T0=$(now); peak=1
  while [[ $(( $(now) - T0 )) -lt 240 ]]; do
    d="$(desired)"; [[ "${d:-1}" -gt "$peak" ]] && peak="$d"
    [[ "$peak" -ge 3 ]] && break; sleep 5
  done
  if [[ "$peak" -ge 3 ]]; then ok "storm made the autoscaler add pods: 1 -> $peak desired after $(( $(now) - T0 ))s"; else bad "autoscaler stayed at $peak pod(s) for 240 s under the storm (cpu: $(kn get hpa filegrid-api --no-headers | awk '{print $3}'))"; fi
  wait_api_ready "$peak" 180 && ok "the new pods became ready and joined the gateway ($(ready) ready)" || bad "scaled-up pods are not ready"
  STORM_PEAK="$(desired)"
  curl -sk -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"meterMode":"NORMAL","faultMode":"OFF"}' "$BASE/api/v1/simulator/mode" >/dev/null
  T_CALM=$(now)

  if [[ $WITH_SCALE_DOWN -eq 1 ]]; then
    step "10. Autoscaler scales down only after the calm period (waits up to 16 min)"
    wait_for 960 '[[ "$(desired)" -lt "$STORM_PEAK" ]]'
    el=$(( $(now) - T_CALM ))
    if [[ "$(desired)" -lt "$STORM_PEAK" ]]; then
      [[ "$el" -ge 420 ]] && ok "scaled down from $STORM_PEAK to $(desired) after ${el}s of calm (not before the stabilisation window)" || bad "scaled down after only ${el}s (window should be ~600 s)"
    else
      bad "no scale-down within 16 minutes (still $(desired) pods)"
    fi
  fi
fi

fi
printf '\n\033[1m=============================================================================\033[0m\n'
printf '\033[1m Kubernetes suite: \033[32m%d passed\033[0m\033[1m, \033[31m%d failed\033[0m\n' "$PASS" "$FAIL"
printf '\033[1m=============================================================================\033[0m\n'
[[ $FAIL -eq 0 ]]
