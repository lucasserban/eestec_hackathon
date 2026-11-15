# Shared by the test scripts: detects WHICH deployment they are talking to and
# gives them one way to reach inside it. Nothing here guesses silently: if no
# running stack is found, RT=none and the callers must fail, not pass.
#
#   RT=k8s      the k3d cluster started by ./start.sh   (context k3d-filegrid)
#   RT=compose  the Docker Compose stack                (./start.sh --compose)
#   TEST_RUNTIME=k8s|compose forces one of them.
#
# Provides: RT, kn (kubectl in the filegrid namespace), rt_exec SERVICE CMD...
#
# Git Bash on Windows rewrites arguments that look like POSIX paths. That must
# be off for commands run INSIDE a container (rt_exec) but must stay on for the
# callers' own curl calls (curl.exe needs /tmp/... turned into a Windows path),
# so it is switched off per call, never exported globally.
K8S_CTX=k3d-filegrid
K8S_NS=filegrid

KUBECTL_BIN=""
if command -v kubectl >/dev/null 2>&1; then KUBECTL_BIN="$(command -v kubectl)"
elif [[ -x .bin/kubectl ]]; then KUBECTL_BIN=".bin/kubectl"
elif [[ -x .bin/kubectl.exe ]]; then KUBECTL_BIN=".bin/kubectl.exe"; fi

kc() { "$KUBECTL_BIN" --context "$K8S_CTX" "$@"; }
kn() { kc -n "$K8S_NS" "$@"; }

RT="${TEST_RUNTIME:-}"
if [[ -z "$RT" ]]; then
  if [[ -n "$KUBECTL_BIN" ]] && kn get deploy filegrid-api >/dev/null 2>&1; then RT=k8s
  elif command -v docker >/dev/null 2>&1 && docker compose ps -q filegrid-api 2>/dev/null | grep -q .; then RT=compose
  else RT=none; fi
fi

# rt_exec SERVICE CMD... : run a command inside the running service.
rt_exec() {
  local svc="$1"; shift
  case "$RT" in
    k8s)
      case "$svc" in
        filegrid-api|gateway|filegrid-ui|simulator|discord-notifier|prometheus|grafana)
          MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' "$KUBECTL_BIN" --context "$K8S_CTX" -n "$K8S_NS" exec "deploy/$svc" -- "$@" ;;
        *) MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' "$KUBECTL_BIN" --context "$K8S_CTX" -n "$K8S_NS" exec "pod/${svc}-0" -- "$@" ;;   # postgres, blobstore-db, minio, ftp-server
      esac ;;
    compose) MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' docker compose exec -T "$svc" "$@" ;;
    *) return 127 ;;
  esac
}
