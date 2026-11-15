#!/usr/bin/env bash
# =============================================================================
# FileGrid PPC — single-command startup. Deploys the WHOLE stack to a local
# Kubernetes cluster (k3d) with horizontal autoscaling of the API.
#
#   ./start.sh                     build + deploy everything (API autoscales 1..6)
#   ./start.sh --scale 3           keep at least 3 filegrid-api pods (autoscale 3..6)
#   ./start.sh --autoscale 2:5     API autoscaling range (min:max, default 1:6)
#   ./start.sh --status            show pods and autoscaler state
#   ./start.sh --down              DELETE the cluster and all its data
#   ./start.sh --reset             same as --down
#
#   ./start.sh --compose [...]     legacy Docker Compose mode (same stack, no
#                                  autoscaling). Compose flags: --scale N
#                                  (fixed replicas), --down (keeps data),
#                                  --reset (deletes data volumes).
#
# On first run it creates .env from .env.example and fills every empty secret
# with a cryptographically random value generated locally. .env is git-ignored;
# no password or key ever lives in the repository.
#
# Kubernetes mode needs only Docker. If k3d / kubectl are missing, pinned and
# checksum-verified binaries are downloaded into ./.bin (git-ignored).
# =============================================================================
set -euo pipefail
cd "$(dirname "$0")"

# Note for Git Bash on Windows: it rewrites arguments that look like POSIX paths.
# That must stay ON for the native curl.exe/k3d.exe/kubectl.exe (they need /c/...
# turned into C:\...), and is switched off only for the one command that passes a
# path INSIDE a container (see ensure_tls).

MODE=k8s
SCALE=""
AUTOSCALE=""
ACTION=up
while [[ $# -gt 0 ]]; do
  case "$1" in
    --scale)     SCALE="${2:?--scale needs a number}"; shift 2 ;;
    --autoscale) AUTOSCALE="${2:?--autoscale needs MIN:MAX}"; shift 2 ;;
    --down)      ACTION=down; shift ;;
    --reset)     ACTION=reset; shift ;;
    --status)    ACTION=status; shift ;;
    --compose)   MODE=compose; shift ;;
    -h|--help)   sed -n '2,24p' "$0"; exit 0 ;;
    *) echo "Unknown option: $1 (try --help)" >&2; exit 1 ;;
  esac
done

c_info()  { printf '\033[1;36m[filegrid]\033[0m %s\n' "$*"; }
c_ok()    { printf '\033[1;32m[filegrid]\033[0m %s\n' "$*"; }
c_warn()  { printf '\033[1;33m[filegrid]\033[0m %s\n' "$*" >&2; }
c_err()   { printf '\033[1;31m[filegrid]\033[0m %s\n' "$*" >&2; }

# --- prerequisites -----------------------------------------------------------
if ! command -v docker >/dev/null 2>&1; then
  c_err "Docker is required: https://docs.docker.com/get-docker/"; exit 1
fi
DC=()
if docker compose version >/dev/null 2>&1; then
  DC=(docker compose)
elif command -v docker-compose >/dev/null 2>&1; then
  DC=(docker-compose)
fi
if [[ "$MODE" == compose && ${#DC[@]} -eq 0 ]]; then
  c_err "Docker Compose v2 is required (docker compose ...)."; exit 1
fi
if ! docker info >/dev/null 2>&1; then
  c_err "Docker daemon is not running (or you lack permission to use it)."; exit 1
fi

# --- secrets -----------------------------------------------------------------
rand_alnum() { ( set +o pipefail; LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom 2>/dev/null | head -c "$1" ); }
rand_b64()   { head -c "$1" /dev/urandom | base64 | tr -d '\n'; }
# GNU base64 decodes with -d, older BSD/macOS versions with -D.
b64d()       { base64 -d 2>/dev/null || base64 -D; }

secret_for() {
  case "$1" in
    FILEGRID_MASTER_KEY) rand_b64 32 ;;      # AES-256 key-encryption key
    FILEGRID_JWT_SECRET) rand_b64 48 ;;      # HMAC-SHA256 signing key
    FILEGRID_API_KEY)    echo "fg_$(rand_alnum 40)" ;;
    DENIS_PASSWORD|LUCAS_PASSWORD) rand_alnum 16 ;;   # typed by hand in demos: shorter than the machine secrets
    *)                   rand_alnum 32 ;;
  esac
}

# Optional integrations stay empty: they are filled in by hand, never generated.
is_optional() { [[ "$1" == "ALERT_WEBHOOK_URL" || "$1" == DISCORD_* ]]; }

# Replace the value of KEY in .env (other lines untouched; file stays private).
set_env_value() {
  local key="$1" value="$2" tmp
  tmp="$(mktemp .env.XXXXXX)"
  awk -v k="$key" -v v="$value" 'index($0, k "=") == 1 { print k "=" v; next } { print }' .env > "$tmp"
  chmod 600 "$tmp" 2>/dev/null || true
  mv "$tmp" .env
}

# Windows checkouts and editors can leave CRLF line endings. A trailing \r makes
# an empty value look filled in (so a secret is never generated) and ends up
# inside values, so strip it. Compared rather than grep'ed: Git Bash's grep may
# hide \r.
normalize_env_line_endings() {
  local tmp
  tmp="$(mktemp .env.XXXXXX)"
  tr -d '\r' < .env > "$tmp"
  if cmp -s .env "$tmp"; then
    rm -f "$tmp"
  else
    chmod 600 "$tmp" 2>/dev/null || true
    mv "$tmp" .env
    c_info "Normalised Windows (CRLF) line endings in .env"
  fi
}

ensure_env() {
  local created=0
  if [[ ! -f .env ]]; then
    c_info "No .env found — generating one with fresh random secrets..."
    ( umask 077; printf '# Generated by start.sh on %s — DO NOT COMMIT.\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > .env )
    created=1
  fi
  normalize_env_line_endings
  # Copy every key of .env.example that .env lacks, and repair required keys
  # that are present but empty (e.g. written empty by an older start.sh run).
  # Empty values are secrets and get generated, unless provided through the
  # environment (e.g. HTTPS_PORT=8443 ./start.sh).
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    [[ "$line" =~ ^([A-Z0-9_]+)=(.*)$ ]] || continue
    local key="${BASH_REMATCH[1]}" default="${BASH_REMATCH[2]}"
    local present=0
    if grep -qE "^${key}=" .env; then
      present=1
      [[ -n "$(grep -E "^${key}=" .env | head -n 1 | cut -d= -f2-)" ]] && continue
      is_optional "$key" && continue
    fi
    local value="${!key:-$default}"
    if [[ -z "$value" ]] && ! is_optional "$key"; then
      value="$(secret_for "$key")"
    fi
    if [[ $present -eq 1 ]]; then
      set_env_value "$key" "$value"
      c_info "Filled empty key $key in .env"
    else
      printf '%s=%s\n' "$key" "$value" >> .env
      [[ $created -eq 0 ]] && c_info "Added missing key $key to .env"
    fi
  done < .env.example
  chmod 600 .env 2>/dev/null || true
}

# =============================================================================
# Docker Compose mode (legacy)
# =============================================================================
compose_main() {
  if [[ "$ACTION" == "down" ]];  then "${DC[@]}" down; exit 0; fi
  if [[ "$ACTION" == "reset" ]]; then "${DC[@]}" down -v --remove-orphans; c_ok "All containers and volumes removed."; exit 0; fi
  if [[ "$ACTION" == "status" ]]; then "${DC[@]}" ps; exit 0; fi

  ensure_env
  # shellcheck disable=SC1091
  set -a; source .env; set +a

  local scale="${SCALE:-1}"
  c_info "Building and starting FileGrid PPC with Docker Compose (filegrid-api replicas: $scale)..."
  "${DC[@]}" up --build -d --scale "filegrid-api=${scale}"

  c_info "Waiting for the gateway to report healthy..."
  local url="https://localhost:${HTTPS_PORT:-443}" i
  for i in $(seq 1 90); do
    if curl -ksf "$url/api/v1/health" >/dev/null 2>&1; then
      break
    fi
    sleep 2
    if [[ $i -eq 90 ]]; then
      c_err "FileGrid did not become healthy in time. Check: ${DC[*]} ps && ${DC[*]} logs filegrid-api"
      exit 1
    fi
  done

  # Export the locally generated CA so it can be imported into a browser.
  "${DC[@]}" cp gateway:/etc/nginx/certs/ca.crt ./filegrid-ca.crt >/dev/null 2>&1 || true

  c_ok "FileGrid PPC is up (Docker Compose)."
  print_summary "$url" "  Scale out:  ./start.sh --compose --scale 3      Stop:  ./start.sh --compose --down"
}

print_summary() {
  cat <<EOF

  Web UI ............ $1
  Login (admin) ..... ${FILEGRID_ADMIN_USER}  /  ${FILEGRID_ADMIN_PASSWORD}
  Field user ........ denis  /  ${DENIS_PASSWORD}      (role FIELD: mobile upload)
  Dispatch user ..... lucas  /  ${LUCAS_PASSWORD}      (role DISPATCH)
  Grafana ........... $1/grafana/   (admin / ${GRAFANA_ADMIN_PASSWORD})
  API health ........ $1/api/v1/health

  TLS uses a locally generated CA. To remove browser warnings, import
  ./filegrid-ca.crt as a trusted authority (or accept the warning once).

$2
EOF
}

# =============================================================================
# Kubernetes mode (k3d)
# =============================================================================
CLUSTER=filegrid
CTX="k3d-${CLUSTER}"
NS=filegrid
BIN_DIR="$(pwd)/.bin"
K3D_VERSION="v5.8.3"
KUBECTL_VERSION="v1.32.3"
K3D="" KUBECTL=""

# SHA-256 of the official k3d v5.8.3 release assets (checksums.txt of the release).
k3d_sha256() {
  case "$1" in
    darwin-amd64)  echo fd0f8e9e8ea4d8bc3674572ca6ed0833b639bf57c43c708616d937377324cfea ;;
    darwin-arm64)  echo 8da468daa7dc7cf7cdd4735f90a9bb05179fa27858250f62e3d8cdf5b5ca0698 ;;
    linux-386)     echo 0f48e31c2ada50bd99f133b9fb19edfbba2cabce589667a1fe628a7208f721ac ;;
    linux-amd64)   echo dbaa79a76ace7f4ca230a1ff41dc7d8a5036a8ad0309e9c54f9bf3836dbe853e ;;
    linux-arm)     echo c4ef4e8008edb55cf347d846a7fc70af319883f9a474167689bd8af04693401d ;;
    linux-arm64)   echo 0b8110f2229631af7402fb828259330985918b08fefd38b7f1b788a1c8687216 ;;
    windows-amd64) echo 655d2aadcb1f0a0dd196c5cbc564687ba945a9547c8e82c9fc532051fb260e22 ;;
    *) return 1 ;;
  esac
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1
  else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

sha256_of_stdin() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum | cut -d' ' -f1
  else shasum -a 256 | cut -d' ' -f1; fi
}

platform() {
  local os arch
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) os=windows ;;
    Darwin) os=darwin ;;
    Linux)  os=linux ;;
    *) c_err "Unsupported OS: $(uname -s)"; exit 1 ;;
  esac
  case "$(uname -m)" in
    x86_64|amd64) arch=amd64 ;;
    aarch64|arm64) arch=arm64 ;;
    armv7l|arm) arch=arm ;;
    i386|i686) arch=386 ;;
    *) c_err "Unsupported CPU: $(uname -m)"; exit 1 ;;
  esac
  echo "${os}-${arch}"
}

# download URL DEST SHA256: fetched to a temp name, verified, then moved into place
# (a failed or partial download never leaves a usable-looking binary behind).
download() {
  local url="$1" dest="$2" want="$3" tries=0
  while :; do
    rm -f "$dest.part"
    if curl -fsSL -o "$dest.part" "$url" && [[ "$(sha256_of "$dest.part")" == "$want" ]]; then
      chmod +x "$dest.part"; mv -f "$dest.part" "$dest"; return 0
    fi
    tries=$((tries + 1))
    if [[ $tries -ge 3 ]]; then rm -f "$dest.part"; c_err "Could not download a verified copy of $url"; exit 1; fi
    sleep 2
  done
}

ensure_tools() {
  local plat ext="" os arch
  plat="$(platform)"; os="${plat%-*}"; arch="${plat#*-}"
  [[ "$os" == windows ]] && ext=".exe"
  mkdir -p "$BIN_DIR"

  if command -v k3d >/dev/null 2>&1; then
    K3D="$(command -v k3d)"
  else
    K3D="$BIN_DIR/k3d$ext"
    local want; want="$(k3d_sha256 "$plat")" || { c_err "No known checksum for k3d on $plat"; exit 1; }
    if [[ ! -x "$K3D" || "$(sha256_of "$K3D")" != "$want" ]]; then
      c_info "Downloading k3d $K3D_VERSION ($plat)..."
      download "https://github.com/k3d-io/k3d/releases/download/${K3D_VERSION}/k3d-${plat}${ext}" "$K3D" "$want"
    fi
  fi

  if command -v kubectl >/dev/null 2>&1; then
    KUBECTL="$(command -v kubectl)"
  else
    KUBECTL="$BIN_DIR/kubectl$ext"
    if [[ ! -x "$KUBECTL" ]]; then
      c_info "Downloading kubectl $KUBECTL_VERSION ($plat)..."
      local base="https://dl.k8s.io/release/${KUBECTL_VERSION}/bin/${os}/${arch}/kubectl${ext}"
      download "$base" "$KUBECTL" "$(curl -fsSL "${base}.sha256")"
    fi
  fi
}

kc() { "$KUBECTL" --context "$CTX" "$@"; }
kn() { kc -n "$NS" "$@"; }

cluster_exists() { "$K3D" cluster list --no-headers 2>/dev/null | awk '{print $1}' | grep -qx "$CLUSTER"; }

ensure_cluster() {
  if cluster_exists; then
    "$K3D" cluster start "$CLUSTER" >/dev/null 2>&1 || true
    return
  fi
  c_info "Creating k3d cluster '$CLUSTER' (1 node, ports ${HTTP_PORT:-80}/${HTTPS_PORT:-443})..."
  rm -f "$BIN_DIR/image-ids"
  "$K3D" cluster create "$CLUSTER" --servers 1 --agents 0 --wait --timeout 240s \
    -p "${HTTP_PORT:-80}:80@loadbalancer" -p "${HTTPS_PORT:-443}:443@loadbalancer" \
    --k3s-arg "--disable=traefik@server:0" \
    --kubeconfig-update-default --kubeconfig-switch-context=false
}

IMAGES=(api ui gateway simulator discord-notifier)
image_dir()  { case "$1" in api) echo filegrid-api ;; ui) echo filegrid-ui ;; gateway) echo gateway ;; simulator) echo simulator ;; discord-notifier) echo discord-notifier ;; esac; }
# Identifies the image CONTENT (its layers). The image id itself changes on every
# build because it includes the build timestamp, which would restart every pod
# on every ./start.sh.
image_id()   { docker image inspect --format '{{join .RootFS.Layers ","}}' "filegrid/$1:local" | sha256_of_stdin | cut -c1-12; }

build_and_import_images() {
  local img
  for img in "${IMAGES[@]}"; do
    c_info "Building image filegrid/$img:local ..."
    docker build -q -t "filegrid/$img:local" "./$(image_dir "$img")" >/dev/null
  done
  touch "$BIN_DIR/image-ids"
  local todo=()
  for img in "${IMAGES[@]}"; do
    if ! grep -qx "$img $(image_id "$img")" "$BIN_DIR/image-ids"; then todo+=("filegrid/$img:local"); fi
  done
  if [[ ${#todo[@]} -gt 0 ]]; then
    c_info "Loading ${#todo[@]} image(s) into the cluster..."
    "$K3D" image import "${todo[@]}" -c "$CLUSTER" >/dev/null
    : > "$BIN_DIR/image-ids"
    for img in "${IMAGES[@]}"; do echo "$img $(image_id "$img")" >> "$BIN_DIR/image-ids"; done
  fi
}

# Local CA + server certificate, generated once (by the gateway image's own
# script, in a throwaway container) and kept in a Secret shared by all gateway
# pods, so every replica presents the same certificate.
ensure_tls() {
  if kn get secret filegrid-tls >/dev/null 2>&1; then
    # Always rewrite it: Compose mode exports its own, different CA to the same file.
    kn get secret filegrid-tls -o 'go-template={{index .data "ca.crt"}}' | b64d > filegrid-ca.crt
    return
  fi
  c_info "Generating the local CA and TLS certificate..."
  local out ca crt key name b64
  out="$(MSYS_NO_PATHCONV=1 docker run --rm -e "TLS_CN=${PUBLIC_HOSTNAME:-localhost}" --entrypoint sh filegrid/gateway:local -c \
    '/docker-entrypoint.d/15-filegrid-certs.sh >&2 && cd /etc/nginx/certs && for f in ca.crt server.crt server.key; do printf "%s " "$f"; base64 -w0 "$f"; echo; done')"
  while read -r name b64; do
    case "$name" in
      ca.crt)     ca="$(printf '%s' "$b64" | b64d)" ;;
      server.crt) crt="$(printf '%s' "$b64" | b64d)" ;;
      server.key) key="$(printf '%s' "$b64" | b64d)" ;;
    esac
  done <<< "$out"
  [[ -n "${ca:-}" && -n "${crt:-}" && -n "${key:-}" ]] || { c_err "TLS generation failed"; exit 1; }
  kn create secret generic filegrid-tls \
    --from-literal="ca.crt=$ca" --from-literal="server.crt=$crt" --from-literal="server.key=$key" >/dev/null
  printf '%s\n' "$ca" > filegrid-ca.crt
}

subst() {
  sed -e "s|__ID_API__|$(image_id api)|g" -e "s|__ID_UI__|$(image_id ui)|g" \
      -e "s|__ID_GATEWAY__|$(image_id gateway)|g" -e "s|__ID_SIM__|$(image_id simulator)|g" \
      -e "s|__ID_NOTIFIER__|$(image_id discord-notifier)|g" \
      -e "s|__HPA_MIN__|$HPA_MIN|g" -e "s|__HPA_MAX__|$HPA_MAX|g"
}

apply_configs() {
  # Plain application config comes straight from the repository files.
  kn create configmap routing-policies --from-file=config/routing-policies.yml --dry-run=client -o yaml | kn apply -f - >/dev/null
  kn create configmap prometheus-config \
    --from-file=prometheus.yml=observability/prometheus/prometheus-k8s.yml \
    --from-file=observability/prometheus/alerts.yml --dry-run=client -o yaml | kn apply -f - >/dev/null
  local d
  for d in alerting dashboards datasources plugins; do
    kn create configmap "grafana-prov-$d" --from-file="observability/grafana/provisioning/$d" --dry-run=client -o yaml | kn apply -f - >/dev/null
  done
  kn create configmap grafana-dashboards --from-file=observability/grafana/dashboards --dry-run=client -o yaml | kn apply -f - >/dev/null
  # Every key of .env (generated secrets + ports) lives in one Secret.
  kn create secret generic filegrid-env --from-env-file=.env --dry-run=client -o yaml | kn apply -f - >/dev/null
}

k8s_status() {
  ensure_tools
  if ! cluster_exists; then c_warn "No '$CLUSTER' cluster. Run ./start.sh"; exit 0; fi
  kn get pods -o wide
  echo
  kn get hpa
}

k8s_down() {
  ensure_tools
  if cluster_exists; then
    c_info "Deleting cluster '$CLUSTER' and all its data..."
    "$K3D" cluster delete "$CLUSTER"
  else
    c_info "No '$CLUSTER' cluster to delete."
  fi
  rm -f "$BIN_DIR/image-ids"
  c_ok "Everything removed."
}

k8s_main() {
  case "$ACTION" in
    status) k8s_status; exit 0 ;;
    down|reset) k8s_down; exit 0 ;;
  esac

  # The Compose stack binds the same host ports.
  if [[ ${#DC[@]} -gt 0 && -n "$("${DC[@]}" ps -q 2>/dev/null || true)" ]]; then
    c_err "The Docker Compose stack is running and holds the same ports."
    c_err "Stop it first:  ./start.sh --compose --down"
    exit 1
  fi

  ensure_env
  # shellcheck disable=SC1091
  set -a; source .env; set +a

  HPA_MIN=1; HPA_MAX=6
  if [[ -n "$AUTOSCALE" ]]; then
    [[ "$AUTOSCALE" =~ ^([0-9]+):([0-9]+)$ ]] || { c_err "--autoscale expects MIN:MAX (e.g. 1:6)"; exit 1; }
    HPA_MIN="${BASH_REMATCH[1]}"; HPA_MAX="${BASH_REMATCH[2]}"
  fi
  if [[ -n "$SCALE" ]]; then
    [[ "$SCALE" =~ ^[0-9]+$ ]] || { c_err "--scale expects a number"; exit 1; }
    HPA_MIN="$SCALE"; [[ "$HPA_MAX" -lt "$HPA_MIN" ]] && HPA_MAX="$HPA_MIN"
  fi
  if [[ "$HPA_MIN" -lt 1 || "$HPA_MAX" -lt "$HPA_MIN" ]]; then c_err "Invalid replica range $HPA_MIN..$HPA_MAX"; exit 1; fi
  if [[ "$HPA_MAX" -gt 6 ]]; then
    c_warn "More than 6 API pods can exhaust the 300 PostgreSQL connections (40 + 24 per pod)."
  fi

  ensure_tools
  ensure_cluster
  build_and_import_images

  c_info "Deploying to Kubernetes (API autoscaling $HPA_MIN..$HPA_MAX)..."
  manifest_namespace | kc apply -f - >/dev/null
  apply_configs
  ensure_tls
  manifest_storage        | subst | kn apply -f - >/dev/null
  manifest_observability  | subst | kn apply -f - >/dev/null
  manifest_app            | subst | kn apply -f - >/dev/null
  manifest_autoscaling    | subst | kn apply -f - >/dev/null
  manifest_netpol         | subst | kn apply -f - >/dev/null

  c_info "Waiting for the workloads to become ready (first start can take a few minutes)..."
  local w
  for w in statefulset/postgres statefulset/blobstore-db statefulset/minio statefulset/ftp-server \
           deployment/filegrid-api deployment/filegrid-ui deployment/gateway \
           deployment/prometheus deployment/grafana deployment/simulator deployment/discord-notifier; do
    kn rollout status "$w" --timeout=600s >/dev/null || { c_err "$w did not become ready. Check: ./start.sh --status ; kubectl --context $CTX -n $NS logs $w"; exit 1; }
  done

  local url="https://localhost:${HTTPS_PORT:-443}" i
  for i in $(seq 1 60); do
    curl -ksf "$url/api/v1/health" >/dev/null 2>&1 && break
    sleep 2
    if [[ $i -eq 60 ]]; then c_err "The gateway is not answering on $url"; exit 1; fi
  done

  c_ok "FileGrid PPC is up (Kubernetes, API autoscaling $HPA_MIN..$HPA_MAX)."
  print_summary "$url" "  Pods:  ./start.sh --status      Scale floor:  ./start.sh --scale 3      Remove everything:  ./start.sh --down"
}

# --- manifests ---------------------------------------------------------------
manifest_namespace() {
  cat <<'YAML'
apiVersion: v1
kind: Namespace
metadata:
  name: filegrid
YAML
}

# Stateful backends: one instance each, data on PersistentVolumeClaims.
manifest_storage() {
  cat <<'YAML'
# ---- metadata PostgreSQL ----------------------------------------------------
apiVersion: v1
kind: Service
metadata: { name: postgres }
spec:
  selector: { app: postgres }
  ports: [{ port: 5432 }]
---
apiVersion: apps/v1
kind: StatefulSet
metadata: { name: postgres }
spec:
  serviceName: postgres
  replicas: 1
  selector: { matchLabels: { app: postgres } }
  template:
    metadata: { labels: { app: postgres, tier: storage } }
    spec:
      enableServiceLinks: false
      containers:
        - name: postgres
          image: postgres:16-alpine
          args: ["postgres", "-c", "max_connections=300", "-c", "shared_buffers=256MB"]
          env:
            - { name: POSTGRES_DB, value: filegrid }
            - { name: POSTGRES_USER, value: filegrid }
            - { name: PGDATA, value: /var/lib/postgresql/data/pgdata }
            - name: POSTGRES_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: POSTGRES_PASSWORD } }
          ports: [{ containerPort: 5432 }]
          readinessProbe:
            exec: { command: ["pg_isready", "-U", "filegrid", "-d", "filegrid"] }
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: 20
          volumeMounts: [{ name: data, mountPath: /var/lib/postgresql/data }]
          resources:
            requests: { cpu: 100m, memory: 256Mi }
            limits: { memory: 1Gi }
  volumeClaimTemplates:
    - metadata: { name: data }
      spec:
        accessModes: ["ReadWriteOnce"]
        resources: { requests: { storage: 5Gi } }
---
# ---- blob PostgreSQL (storage backend #1: DB large objects) ------------------
apiVersion: v1
kind: Service
metadata: { name: blobstore-db }
spec:
  selector: { app: blobstore-db }
  ports: [{ port: 5432 }]
---
apiVersion: apps/v1
kind: StatefulSet
metadata: { name: blobstore-db }
spec:
  serviceName: blobstore-db
  replicas: 1
  selector: { matchLabels: { app: blobstore-db } }
  template:
    metadata: { labels: { app: blobstore-db, tier: storage } }
    spec:
      enableServiceLinks: false
      containers:
        - name: postgres
          image: postgres:16-alpine
          args: ["postgres", "-c", "max_connections=200", "-c", "shared_buffers=256MB"]
          env:
            - { name: POSTGRES_DB, value: blobstore }
            - { name: POSTGRES_USER, value: blobstore }
            - { name: PGDATA, value: /var/lib/postgresql/data/pgdata }
            - name: POSTGRES_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: BLOBSTORE_DB_PASSWORD } }
          ports: [{ containerPort: 5432 }]
          readinessProbe:
            exec: { command: ["pg_isready", "-U", "blobstore", "-d", "blobstore"] }
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: 20
          volumeMounts: [{ name: data, mountPath: /var/lib/postgresql/data }]
          resources:
            requests: { cpu: 100m, memory: 256Mi }
            limits: { memory: 1Gi }
  volumeClaimTemplates:
    - metadata: { name: data }
      spec:
        accessModes: ["ReadWriteOnce"]
        resources: { requests: { storage: 10Gi } }
---
# ---- MinIO (storage backend #2: S3) -----------------------------------------
apiVersion: v1
kind: Service
metadata: { name: minio }
spec:
  selector: { app: minio }
  ports: [{ port: 9000 }]
---
apiVersion: apps/v1
kind: StatefulSet
metadata: { name: minio }
spec:
  serviceName: minio
  replicas: 1
  selector: { matchLabels: { app: minio } }
  template:
    metadata: { labels: { app: minio, tier: storage } }
    spec:
      enableServiceLinks: false
      containers:
        - name: minio
          image: pgsty/minio:RELEASE.2026-08-04T00-00-00Z
          args: ["server", "/data", "--address", ":9000", "--console-address", ":9001"]
          env:
            - { name: MINIO_BROWSER, value: "off" }
            - name: MINIO_ROOT_USER
              valueFrom: { secretKeyRef: { name: filegrid-env, key: MINIO_ROOT_USER } }
            - name: MINIO_ROOT_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: MINIO_ROOT_PASSWORD } }
          ports: [{ containerPort: 9000 }]
          readinessProbe:
            tcpSocket: { port: 9000 }
            periodSeconds: 5
            failureThreshold: 30
          volumeMounts: [{ name: data, mountPath: /data }]
          resources:
            requests: { cpu: 100m, memory: 256Mi }
            limits: { memory: 1Gi }
  volumeClaimTemplates:
    - metadata: { name: data }
      spec:
        accessModes: ["ReadWriteOnce"]
        resources: { requests: { storage: 20Gi } }
---
# ---- FTP (storage backend #3). Passive data ports are reached pod-to-pod. -----
apiVersion: v1
kind: Service
metadata: { name: ftp-server }
spec:
  # Headless: clients connect to the pod IP itself. Through a ClusterIP, FTP
  # clients send passive data connections to the Service IP, where only port 21
  # is mapped, and every transfer times out.
  clusterIP: None
  selector: { app: ftp-server }
  ports: [{ port: 21 }]
---
apiVersion: apps/v1
kind: StatefulSet
metadata: { name: ftp-server }
spec:
  serviceName: ftp-server
  replicas: 1
  selector: { matchLabels: { app: ftp-server } }
  template:
    metadata: { labels: { app: ftp-server, tier: storage } }
    spec:
      enableServiceLinks: false
      containers:
        - name: ftp
          image: delfer/alpine-ftp-server:latest
          env:
            - name: FTP_USER
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FTP_USER } }
            - name: FTP_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FTP_PASSWORD } }
            - { name: USERS, value: "$(FTP_USER)|$(FTP_PASSWORD)|/ftp/data" }
            - { name: MIN_PORT, value: "21000" }
            - { name: MAX_PORT, value: "21100" }
          ports: [{ containerPort: 21 }]
          readinessProbe:
            tcpSocket: { port: 21 }
            periodSeconds: 5
            failureThreshold: 30
          volumeMounts: [{ name: data, mountPath: /ftp/data }]
          resources:
            requests: { cpu: 50m, memory: 64Mi }
            limits: { memory: 512Mi }
  volumeClaimTemplates:
    - metadata: { name: data }
      spec:
        accessModes: ["ReadWriteOnce"]
        resources: { requests: { storage: 10Gi } }
---
# ---- shared upload staging (chunks); all API pods mount it ---------------------
apiVersion: v1
kind: PersistentVolumeClaim
metadata: { name: upload-staging }
spec:
  accessModes: ["ReadWriteOnce"]
  resources: { requests: { storage: 20Gi } }
YAML
}

manifest_observability() {
  cat <<'YAML'
# ---- Prometheus (pod discovery needs read access to pods) ---------------------
apiVersion: v1
kind: ServiceAccount
metadata: { name: prometheus }
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata: { name: prometheus-pod-reader }
rules:
  - apiGroups: [""]
    resources: ["pods"]
    verbs: ["get", "list", "watch"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata: { name: prometheus-pod-reader }
roleRef: { apiGroup: rbac.authorization.k8s.io, kind: Role, name: prometheus-pod-reader }
subjects: [{ kind: ServiceAccount, name: prometheus }]
---
apiVersion: v1
kind: PersistentVolumeClaim
metadata: { name: prom-data }
spec:
  accessModes: ["ReadWriteOnce"]
  resources: { requests: { storage: 5Gi } }
---
apiVersion: v1
kind: Service
metadata: { name: prometheus }
spec:
  selector: { app: prometheus }
  ports: [{ port: 9090 }]
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: prometheus }
spec:
  replicas: 1
  strategy: { type: Recreate }
  selector: { matchLabels: { app: prometheus } }
  template:
    metadata: { labels: { app: prometheus } }
    spec:
      serviceAccountName: prometheus
      enableServiceLinks: false
      securityContext: { runAsUser: 65534, runAsGroup: 65534, fsGroup: 65534, runAsNonRoot: true }
      containers:
        - name: prometheus
          image: prom/prometheus:v3.5.0
          args:
            - --config.file=/etc/prometheus/prometheus.yml
            - --storage.tsdb.path=/prometheus
            - --storage.tsdb.retention.time=7d
          ports: [{ containerPort: 9090 }]
          readinessProbe: { httpGet: { path: /-/ready, port: 9090 }, periodSeconds: 5, failureThreshold: 20 }
          volumeMounts:
            - { name: config, mountPath: /etc/prometheus, readOnly: true }
            - { name: data, mountPath: /prometheus }
          resources:
            requests: { cpu: 100m, memory: 256Mi }
            limits: { memory: 1Gi }
      volumes:
        - { name: config, configMap: { name: prometheus-config } }
        - { name: data, persistentVolumeClaim: { claimName: prom-data } }
---
# ---- Grafana -------------------------------------------------------------------
apiVersion: v1
kind: PersistentVolumeClaim
metadata: { name: grafana-data }
spec:
  accessModes: ["ReadWriteOnce"]
  resources: { requests: { storage: 1Gi } }
---
apiVersion: v1
kind: Service
metadata: { name: grafana }
spec:
  selector: { app: grafana }
  ports: [{ port: 3000 }]
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: grafana }
spec:
  replicas: 1
  strategy: { type: Recreate }
  selector: { matchLabels: { app: grafana } }
  template:
    metadata: { labels: { app: grafana } }
    spec:
      enableServiceLinks: false
      securityContext: { runAsUser: 472, runAsGroup: 472, fsGroup: 472, runAsNonRoot: true }
      containers:
        - name: grafana
          image: grafana/grafana:12.1.1
          env:
            - { name: GF_SECURITY_ADMIN_USER, value: admin }
            - name: GF_SECURITY_ADMIN_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: GRAFANA_ADMIN_PASSWORD } }
            - name: PUBLIC_HOSTNAME
              valueFrom: { secretKeyRef: { name: filegrid-env, key: PUBLIC_HOSTNAME } }
            - name: HTTPS_PORT
              valueFrom: { secretKeyRef: { name: filegrid-env, key: HTTPS_PORT } }
            - { name: GF_SERVER_ROOT_URL, value: "https://$(PUBLIC_HOSTNAME):$(HTTPS_PORT)/grafana/" }
            - { name: GF_SERVER_SERVE_FROM_SUB_PATH, value: "true" }
            - { name: GF_USERS_ALLOW_SIGN_UP, value: "false" }
            - { name: GF_ANALYTICS_REPORTING_ENABLED, value: "false" }
            - { name: GF_ANALYTICS_CHECK_FOR_UPDATES, value: "false" }
            - { name: GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES, value: "false" }
            - { name: GF_NEWS_NEWS_FEED_ENABLED, value: "false" }
            - { name: GF_DASHBOARDS_DEFAULT_HOME_DASHBOARD_PATH, value: /etc/grafana/dashboards/filegrid.json }
            - { name: GF_AUTH_ANONYMOUS_ENABLED, value: "true" }
            - { name: GF_AUTH_ANONYMOUS_ORG_NAME, value: "Main Org." }
            - { name: GF_AUTH_ANONYMOUS_ORG_ROLE, value: Viewer }
            - { name: GF_SECURITY_ALLOW_EMBEDDING, value: "true" }
            - { name: GF_USERS_DEFAULT_THEME, value: dark }
            - { name: GF_PATHS_PLUGINS, value: /tmp/grafana-plugins }
            - { name: GF_PLUGINS_PREINSTALL_DISABLED, value: "true" }
            - { name: GF_PLUGINS_PUBLIC_KEY_RETRIEVAL_DISABLED, value: "true" }
            - { name: GF_PLUGINS_DISABLE_PLUGINS, value: "grafana-lokiexplore-app,grafana-pyroscope-app,grafana-exploretraces-app,grafana-metricsdrilldown-app" }
            - { name: GF_SNAPSHOTS_EXTERNAL_ENABLED, value: "false" }
            - { name: GF_PUBLIC_DASHBOARDS_ENABLED, value: "false" }
            - { name: GF_CONNECTIONS_HIDE_ADD_NEW_CONNECTION, value: "true" }
            - { name: GF_HELP_ENABLED, value: "false" }
          ports: [{ containerPort: 3000 }]
          readinessProbe: { httpGet: { path: /api/health, port: 3000 }, periodSeconds: 5, failureThreshold: 30 }
          volumeMounts:
            - { name: prov-alerting, mountPath: /etc/grafana/provisioning/alerting, readOnly: true }
            - { name: prov-dashboards, mountPath: /etc/grafana/provisioning/dashboards, readOnly: true }
            - { name: prov-datasources, mountPath: /etc/grafana/provisioning/datasources, readOnly: true }
            - { name: prov-plugins, mountPath: /etc/grafana/provisioning/plugins, readOnly: true }
            - { name: dashboards, mountPath: /etc/grafana/dashboards, readOnly: true }
            - { name: data, mountPath: /var/lib/grafana }
          resources:
            requests: { cpu: 100m, memory: 192Mi }
            limits: { memory: 768Mi }
      volumes:
        - { name: prov-alerting, configMap: { name: grafana-prov-alerting } }
        - { name: prov-dashboards, configMap: { name: grafana-prov-dashboards } }
        - { name: prov-datasources, configMap: { name: grafana-prov-datasources } }
        - { name: prov-plugins, configMap: { name: grafana-prov-plugins } }
        - { name: dashboards, configMap: { name: grafana-dashboards } }
        - { name: data, persistentVolumeClaim: { claimName: grafana-data } }
YAML
}

# The application tier: API (autoscaled), UI, gateway, simulator, notifier.
manifest_app() {
  cat <<'YAML'
# ---- filegrid-api: headless Service => DNS returns every ready pod ------------
apiVersion: v1
kind: Service
metadata: { name: filegrid-api }
spec:
  clusterIP: None
  selector: { app: filegrid-api }
  ports: [{ name: http, port: 8080 }]
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: filegrid-api }
spec:
  # replicas is owned by the HorizontalPodAutoscaler.
  selector: { matchLabels: { app: filegrid-api } }
  strategy:
    type: RollingUpdate
    rollingUpdate: { maxUnavailable: 0, maxSurge: 1 }
  template:
    metadata:
      labels: { app: filegrid-api }
      annotations: { filegrid/image-id: "__ID_API__" }
    spec:
      enableServiceLinks: false
      # Long uploads/downloads (proxy timeout is 600 s) get time to finish when
      # the autoscaler removes a pod.
      terminationGracePeriodSeconds: 330
      securityContext: { runAsUser: 999, runAsGroup: 999, fsGroup: 999, runAsNonRoot: true }
      initContainers:
        - name: wait-for-databases
          image: postgres:16-alpine
          command:
            - sh
            - -c
            - |
              until pg_isready -h postgres -U filegrid -d filegrid; do sleep 2; done
              until pg_isready -h blobstore-db -U blobstore -d blobstore; do sleep 2; done
          resources:
            requests: { cpu: 10m, memory: 16Mi }
      containers:
        - name: api
          image: filegrid/api:local
          imagePullPolicy: IfNotPresent
          ports: [{ name: http, containerPort: 8080 }]
          env:
            - { name: DB_URL, value: "jdbc:postgresql://postgres:5432/filegrid" }
            - { name: DB_USER, value: filegrid }
            - name: DB_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: POSTGRES_PASSWORD } }
            - { name: BLOBSTORE_DB_URL, value: "jdbc:postgresql://blobstore-db:5432/blobstore" }
            - { name: BLOBSTORE_DB_USER, value: blobstore }
            - name: BLOBSTORE_DB_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: BLOBSTORE_DB_PASSWORD } }
            - { name: S3_ENDPOINT, value: "http://minio:9000" }
            - name: S3_ACCESS_KEY
              valueFrom: { secretKeyRef: { name: filegrid-env, key: MINIO_ROOT_USER } }
            - name: S3_SECRET_KEY
              valueFrom: { secretKeyRef: { name: filegrid-env, key: MINIO_ROOT_PASSWORD } }
            - { name: S3_BUCKET, value: filegrid }
            - { name: FTP_HOST, value: ftp-server }
            - { name: FTP_PORT, value: "21" }
            - name: FTP_USER
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FTP_USER } }
            - name: FTP_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FTP_PASSWORD } }
            - name: ADMIN_USER
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FILEGRID_ADMIN_USER } }
            - name: ADMIN_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FILEGRID_ADMIN_PASSWORD } }
            - name: JWT_SECRET
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FILEGRID_JWT_SECRET } }
            - name: API_KEY
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FILEGRID_API_KEY } }
            - name: DENIS_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DENIS_PASSWORD } }
            - name: LUCAS_PASSWORD
              valueFrom: { secretKeyRef: { name: filegrid-env, key: LUCAS_PASSWORD } }
            # Default accounts, created only if missing (start.sh generates the passwords).
            - { name: DEFAULT_USERS, value: "denis:FIELD:$(DENIS_PASSWORD),lucas:DISPATCH:$(LUCAS_PASSWORD)" }
            - name: MASTER_KEY
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FILEGRID_MASTER_KEY } }
            - name: ALERT_WEBHOOK_URL
              valueFrom: { secretKeyRef: { name: filegrid-env, key: ALERT_WEBHOOK_URL, optional: true } }
            - { name: ALERT_NOTIFIER_URL, value: "http://discord-notifier:8095/alerts" }
            - name: ALERT_NOTIFIER_TOKEN
              valueFrom: { secretKeyRef: { name: filegrid-env, key: ALERT_NOTIFIER_TOKEN } }
            - { name: SIMULATOR_URL, value: "http://simulator:8090" }
            - { name: POLICY_SEED_FILE, value: /config/routing-policies.yml }
            - { name: UPLOAD_STAGING_DIR, value: /data/staging }
            - { name: LOGGING_STRUCTURED_FORMAT_CONSOLE, value: logstash }
            - { name: SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE, value: 300s }
            - name: JAVA_TOOL_OPTIONS
              value: "-XX:MaxRAMPercentage=60 -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom"
          startupProbe:
            httpGet: { path: /actuator/health/readiness, port: 8080 }
            periodSeconds: 5
            failureThreshold: 60
          readinessProbe:
            httpGet: { path: /actuator/health/readiness, port: 8080 }
            periodSeconds: 10
            timeoutSeconds: 3
            failureThreshold: 3
          livenessProbe:
            httpGet: { path: /actuator/health/liveness, port: 8080 }
            periodSeconds: 15
            timeoutSeconds: 5
            failureThreshold: 6
          lifecycle:
            # Let the endpoint controller drop this pod from DNS before shutdown starts.
            preStop: { exec: { command: ["sleep", "10"] } }
          volumeMounts:
            - { name: policies, mountPath: /config/routing-policies.yml, subPath: routing-policies.yml, readOnly: true }
            - { name: staging, mountPath: /data/staging }
          resources:
            requests: { cpu: 500m, memory: 768Mi }
            limits: { memory: 1Gi }
      volumes:
        - { name: policies, configMap: { name: routing-policies } }
        - { name: staging, persistentVolumeClaim: { claimName: upload-staging } }
---
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata: { name: filegrid-api }
spec:
  maxUnavailable: 1
  selector: { matchLabels: { app: filegrid-api } }
---
# ---- filegrid-ui -----------------------------------------------------------------
apiVersion: v1
kind: Service
metadata: { name: filegrid-ui }
spec:
  selector: { app: filegrid-ui }
  ports: [{ port: 80 }]
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: filegrid-ui }
spec:
  selector: { matchLabels: { app: filegrid-ui } }
  template:
    metadata:
      labels: { app: filegrid-ui }
      annotations: { filegrid/image-id: "__ID_UI__" }
    spec:
      enableServiceLinks: false
      containers:
        - name: ui
          image: filegrid/ui:local
          imagePullPolicy: IfNotPresent
          ports: [{ containerPort: 80 }]
          readinessProbe: { httpGet: { path: /, port: 80 }, periodSeconds: 5 }
          resources:
            requests: { cpu: 50m, memory: 32Mi }
            limits: { memory: 128Mi }
---
# ---- gateway: TLS + least_conn balancing across API pods ---------------------------
apiVersion: v1
kind: Service
metadata: { name: gateway }
spec:
  type: LoadBalancer
  # Keep the client address for audit logs and login throttling.
  externalTrafficPolicy: Local
  selector: { app: gateway }
  ports:
    - { name: http, port: 80, targetPort: 80 }
    - { name: https, port: 443, targetPort: 443 }
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: gateway }
spec:
  selector: { matchLabels: { app: gateway } }
  template:
    metadata:
      labels: { app: gateway }
      annotations: { filegrid/image-id: "__ID_GATEWAY__" }
    spec:
      enableServiceLinks: false
      containers:
        - name: gateway
          image: filegrid/gateway:local
          imagePullPolicy: IfNotPresent
          env:
            # nginx's resolver ignores search domains, so use fully qualified names.
            - { name: API_HOST, value: filegrid-api.filegrid.svc.cluster.local }
            - { name: UI_HOST, value: filegrid-ui.filegrid.svc.cluster.local }
            - { name: GRAFANA_HOST, value: grafana.filegrid.svc.cluster.local }
            - name: TLS_CN
              valueFrom: { secretKeyRef: { name: filegrid-env, key: PUBLIC_HOSTNAME } }
            - name: PUBLIC_HTTPS_PORT
              valueFrom: { secretKeyRef: { name: filegrid-env, key: HTTPS_PORT } }
          ports: [{ containerPort: 80 }, { containerPort: 443 }]
          readinessProbe: { httpGet: { path: /healthz, port: 80 }, periodSeconds: 5, failureThreshold: 12 }
          volumeMounts: [{ name: tls, mountPath: /etc/nginx/certs, readOnly: true }]
          resources:
            requests: { cpu: 100m, memory: 64Mi }
            limits: { memory: 256Mi }
      volumes:
        - { name: tls, secret: { secretName: filegrid-tls } }
---
# ---- smart-meter simulator (single replica) --------------------------------------
apiVersion: v1
kind: Service
metadata: { name: simulator }
spec:
  selector: { app: simulator }
  ports: [{ port: 8090 }]
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: simulator }
spec:
  replicas: 1
  strategy: { type: Recreate }
  selector: { matchLabels: { app: simulator } }
  template:
    metadata:
      labels: { app: simulator }
      annotations: { filegrid/image-id: "__ID_SIM__" }
    spec:
      enableServiceLinks: false
      securityContext: { runAsUser: 10002, runAsGroup: 10002, runAsNonRoot: true }
      containers:
        - name: simulator
          image: filegrid/simulator:local
          imagePullPolicy: IfNotPresent
          env:
            - { name: FILEGRID_BASE_URL, value: "https://gateway" }
            - name: FILEGRID_API_KEY
              valueFrom: { secretKeyRef: { name: filegrid-env, key: FILEGRID_API_KEY } }
            - { name: FILEGRID_CA_CERT, value: /certs/ca.crt }
            - { name: SIM_METER_MODE, value: NORMAL }
            - { name: SIM_FAULT_MODE, value: "OFF" }
            - { name: SIM_NORMAL_RPS, value: "5" }
            - { name: SIM_STORM_MULTIPLIER, value: "10" }
            - { name: SIM_METER_COUNT, value: "3000" }
          ports: [{ containerPort: 8090 }]
          readinessProbe: { httpGet: { path: /healthz, port: 8090 }, periodSeconds: 5, failureThreshold: 12 }
          volumeMounts: [{ name: ca, mountPath: /certs, readOnly: true }]
          resources:
            requests: { cpu: 50m, memory: 64Mi }
            limits: { memory: 256Mi }
      volumes:
        - name: ca
          secret:
            secretName: filegrid-tls
            items: [{ key: ca.crt, path: ca.crt }]
---
# ---- Discord alert notifier + watchdog (single replica: in-memory queue) ----------
apiVersion: v1
kind: Service
metadata: { name: discord-notifier }
spec:
  selector: { app: discord-notifier }
  ports: [{ port: 8095 }]
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: discord-notifier }
spec:
  replicas: 1
  strategy: { type: Recreate }
  selector: { matchLabels: { app: discord-notifier } }
  template:
    metadata:
      labels: { app: discord-notifier }
      annotations: { filegrid/image-id: "__ID_NOTIFIER__" }
    spec:
      enableServiceLinks: false
      securityContext: { runAsUser: 10003, runAsGroup: 10003, runAsNonRoot: true }
      containers:
        - name: notifier
          image: filegrid/discord-notifier:local
          imagePullPolicy: IfNotPresent
          env:
            - name: ALERT_NOTIFIER_TOKEN
              valueFrom: { secretKeyRef: { name: filegrid-env, key: ALERT_NOTIFIER_TOKEN } }
            - name: DISCORD_BOT_TOKEN
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DISCORD_BOT_TOKEN, optional: true } }
            - name: DISCORD_GUILD_ID
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DISCORD_GUILD_ID, optional: true } }
            - name: DISCORD_ADMIN_CHANNEL_ID
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DISCORD_ADMIN_CHANNEL_ID, optional: true } }
            - name: DISCORD_DISPATCH_CHANNEL_ID
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DISCORD_DISPATCH_CHANNEL_ID, optional: true } }
            - name: DISCORD_ADMIN_ROLE_ID
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DISCORD_ADMIN_ROLE_ID, optional: true } }
            - name: DISCORD_DISPATCH_ROLE_ID
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DISCORD_DISPATCH_ROLE_ID, optional: true } }
            - name: DISCORD_DISPATCH_RULES
              valueFrom: { secretKeyRef: { name: filegrid-env, key: DISCORD_DISPATCH_RULES, optional: true } }
          ports: [{ containerPort: 8095 }]
          readinessProbe: { httpGet: { path: /healthz, port: 8095 }, periodSeconds: 5, failureThreshold: 12 }
          resources:
            requests: { cpu: 25m, memory: 64Mi }
            limits: { memory: 128Mi }
YAML
}

manifest_autoscaling() {
  cat <<'YAML'
# API: scale on CPU and memory. Fast up, slow down, so in-flight uploads finish.
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata: { name: filegrid-api }
spec:
  scaleTargetRef: { apiVersion: apps/v1, kind: Deployment, name: filegrid-api }
  minReplicas: __HPA_MIN__
  maxReplicas: __HPA_MAX__
  metrics:
    - type: Resource
      resource: { name: cpu, target: { type: Utilization, averageUtilization: 60 } }
    - type: Resource
      resource: { name: memory, target: { type: AverageValue, averageValue: 820Mi } }
  behavior:
    scaleUp:
      stabilizationWindowSeconds: 0
      selectPolicy: Max
      policies: [{ type: Pods, value: 2, periodSeconds: 30 }]
    scaleDown:
      stabilizationWindowSeconds: 600
      policies: [{ type: Pods, value: 1, periodSeconds: 120 }]
---
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata: { name: gateway }
spec:
  scaleTargetRef: { apiVersion: apps/v1, kind: Deployment, name: gateway }
  minReplicas: 1
  maxReplicas: 3
  metrics:
    - type: Resource
      resource: { name: cpu, target: { type: Utilization, averageUtilization: 70 } }
  behavior:
    scaleDown: { stabilizationWindowSeconds: 300 }
---
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata: { name: filegrid-ui }
spec:
  scaleTargetRef: { apiVersion: apps/v1, kind: Deployment, name: filegrid-ui }
  minReplicas: 1
  maxReplicas: 2
  metrics:
    - type: Resource
      resource: { name: cpu, target: { type: Utilization, averageUtilization: 70 } }
  behavior:
    scaleDown: { stabilizationWindowSeconds: 300 }
YAML
}

# Network segmentation (the Compose internal networks, as ingress rules).
manifest_netpol() {
  cat <<'YAML'
# Storage backends accept traffic from the API only: FileGrid stays the single
# path to the data.
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: storage-only-from-api }
spec:
  podSelector: { matchLabels: { tier: storage } }
  policyTypes: [Ingress]
  ingress:
    - from: [{ podSelector: { matchLabels: { app: filegrid-api } } }]
---
# The API is reached by the gateway, Prometheus and the notifier watchdog;
# nothing else inside the cluster talks to it.
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: api-ingress }
spec:
  podSelector: { matchLabels: { app: filegrid-api } }
  policyTypes: [Ingress]
  ingress:
    - from:
        - podSelector: { matchLabels: { app: gateway } }
        - podSelector: { matchLabels: { app: prometheus } }
        - podSelector: { matchLabels: { app: discord-notifier } }
YAML
}

if [[ "$MODE" == compose ]]; then compose_main; else k8s_main; fi
