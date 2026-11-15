#!/usr/bin/env bash
# =============================================================================
# Corrupt a stored object DIRECTLY inside a storage container — FileGrid is not
# involved at all (simulates a rogue admin / disk corruption / attacker).
#
#   ./scripts/tamper-in-storage.sh FTP <storageKey> [offset]
#   ./scripts/tamper-in-storage.sh DB  <storageKey> [offset]
#
# The storageKey is shown in the UI file details (e.g.
# fault_records/2026/11/14/3f6c...). Then click "Verify integrity".
# (S3/MinIO keeps objects in its own on-disk format; use the UI "Tamper" button
#  or POST /api/v1/chaos/tamper/{fileId} for S3.)
# =============================================================================
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib-runtime.sh
[[ "$RT" != none ]] || { echo "No running FileGrid stack found (k3d cluster or Docker Compose)"; exit 1; }
STORAGE="${1:?storage: FTP or DB}"; KEY="${2:?storage key}"; OFFSET="${3:-100}"
[[ "$KEY" =~ ^[A-Za-z0-9_/.-]+$ ]] || { echo "unexpected characters in key"; exit 1; }
[[ "$OFFSET" =~ ^[0-9]+$ ]] || { echo "offset must be a number"; exit 1; }

case "$STORAGE" in
  FTP)
    rt_exec ftp-server sh -c "printf 'X' | dd of='/ftp/data/$KEY' bs=1 seek=$OFFSET conv=notrunc 2>/dev/null && echo 'byte $OFFSET of /ftp/data/$KEY overwritten'"
    ;;
  DB)
    rt_exec blobstore-db psql -U blobstore -d blobstore -v ON_ERROR_STOP=1 -c \
      "SELECT object_key, lo_put(lo_oid, $OFFSET, '\\x58'::bytea) IS NULL AS tampered FROM blob_objects WHERE object_key = '$KEY';"
    ;;
  *) echo "storage must be FTP or DB"; exit 1 ;;
esac
echo "Now verify the file in the UI (or GET /api/v1/files/{id}/verify): FileGrid will report CORRUPTED with proof."
