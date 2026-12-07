#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
if [[ -f "$ROOT_DIR/private/ops.env" ]]; then
    # Optional local overrides (gitignored under private/)
    # shellcheck disable=SC1091
    source "$ROOT_DIR/private/ops.env"
fi

SSH_HOST="${TODO_SSH_HOST:-myserver}"
REMOTE_DIR="${TODO_REMOTE_DIR:-/opt/thought-todo/server}"
REMOTE_DB="${TODO_REMOTE_DB:-/var/lib/thought-todo/todo.sqlite3}"
REMOTE_BACKUP_DIR="${TODO_REMOTE_BACKUP_DIR:-/var/backups/thought-todo}"
SERVICE_NAME="${TODO_SERVICE:-thought-todo}"
SERVICE_PORT="${TODO_PORT:-8767}"
TLS_CERT="${TODO_TLS_CERT:-}"
LOCAL_BACKUP_DIR="${TODO_LOCAL_BACKUP_DIR:-$ROOT_DIR/private/backups}"

usage() {
    cat <<'EOF'
Usage: scripts/ops.sh <command> [args]

Lightweight maintenance commands for Thought Todo:
  status                 Inspect service, /healthz, DB stats, backups, disk, and TLS cert
  logs [N | -f]          Show recent N lines (default 50) or follow (-f) systemd logs
  backup                 Create an immediate verified SQLite backup on the server
  pull-backup            Create a backup on the server and pull it to private/backups/
  install-backup         Install & enable daily systemd backup timer on the server
  apk [--install] [out]  Build signed Android APK (optionally adb install -r)

Environment overrides (or place them in private/ops.env):
  TODO_SSH_HOST, TODO_REMOTE_DIR, TODO_REMOTE_DB, TODO_REMOTE_BACKUP_DIR,
  TODO_SERVICE, TODO_PORT, TODO_TLS_CERT, TODO_LOCAL_BACKUP_DIR
EOF
}

cmd_status() {
    ssh "$SSH_HOST" "bash -s" -- "$SERVICE_NAME" "$SERVICE_PORT" "$REMOTE_DB" "$REMOTE_BACKUP_DIR" "$TLS_CERT" <<'REMOTE_STATUS'
set -euo pipefail
SERVICE_NAME="$1"
SERVICE_PORT="$2"
REMOTE_DB="$3"
REMOTE_BACKUP_DIR="$4"
TLS_CERT="${5:-}"
SUDO=""
if [[ "$(id -u)" -ne 0 ]]; then
    SUDO="sudo"
fi

echo "--- Service ---"
state="$($SUDO systemctl is-active "$SERVICE_NAME" 2>/dev/null || true)"
since="$($SUDO systemctl show -p ActiveEnterTimestamp --value "$SERVICE_NAME" 2>/dev/null || true)"
echo "systemd: ${state:-unknown} (since: ${since:-n/a})"
if health="$(curl -fsS --max-time 3 "http://127.0.0.1:${SERVICE_PORT}/healthz" 2>/dev/null)"; then
    echo "healthz: $health"
else
    echo "healthz: UNREACHABLE"
fi

echo ""
echo "--- Database ---"
if $SUDO test -f "$REMOTE_DB"; then
    $SUDO python3 - "$REMOTE_DB" <<'PY'
import os, sqlite3, sys
from pathlib import Path
db_path = Path(sys.argv[1])
size_kb = os.path.getsize(db_path) / 1024
uri = db_path.as_uri() + "?mode=ro"
con = sqlite3.connect(uri, uri=True, timeout=3)
try:
    sync_v = con.execute("SELECT value FROM meta WHERE key='sync_version'").fetchone()
    active_items = con.execute("SELECT count(*) FROM items WHERE deleted=0").fetchone()[0]
    unresolved = con.execute("SELECT count(*) FROM items WHERE deleted=0 AND resolved=0").fetchone()[0]
    captures = dict(con.execute("SELECT state, count(*) FROM captures GROUP BY state").fetchall())
    print(f"path: {db_path} ({size_kb:.1f} KB)")
    print(f"sync_version: {sync_v[0] if sync_v else 0} | active_items: {active_items} (unresolved: {unresolved})")
    print(f"captures: done={captures.get('done', 0)}, queued={captures.get('queued', 0)}, "
          f"processing={captures.get('processing', 0)}, failed={captures.get('failed', 0)}")
finally:
    con.close()
PY
else
    echo "Database not found at $REMOTE_DB"
fi

echo ""
echo "--- Backups ---"
timer_state="$($SUDO systemctl is-active "${SERVICE_NAME}-backup.timer" 2>/dev/null || true)"
echo "backup timer: ${timer_state:-not installed}"
if $SUDO test -d "$REMOTE_BACKUP_DIR"; then
    latest="$($SUDO ls -1t "$REMOTE_BACKUP_DIR"/*.sqlite3 2>/dev/null | head -n 1 || true)"
    count="$($SUDO ls -1 "$REMOTE_BACKUP_DIR"/*.sqlite3 2>/dev/null | wc -l | tr -d ' ')"
    if [[ -n "$latest" ]]; then
        size="$($SUDO du -h "$latest" | awk '{print $1}')"
        echo "latest backup: $latest ($size, total $count files)"
    else
        echo "latest backup: none"
    fi
else
    echo "backup dir: $REMOTE_BACKUP_DIR (not created yet)"
fi

echo ""
echo "--- Disk & TLS ---"
df -h "$(dirname "$REMOTE_DB")" | awk 'NR==1 || NR==2 {print}'
cert="$TLS_CERT"
if [[ -z "$cert" ]]; then
    cert="$($SUDO sh -c 'ls /etc/letsencrypt/live/todo.*/fullchain.pem 2>/dev/null | head -n 1' || true)"
fi
if [[ -n "$cert" ]] && $SUDO test -f "$cert"; then
    end_date="$($SUDO openssl x509 -in "$cert" -noout -enddate 2>/dev/null | cut -d= -f2-)"
    echo "TLS cert ($cert): expires $end_date"
fi
REMOTE_STATUS
}

cmd_logs() {
    local arg="${1:-50}"
    if [[ "$arg" == "-f" ]]; then
        ssh -t "$SSH_HOST" "SUDO=''; [ \"\$(id -u)\" -ne 0 ] && SUDO=sudo; \$SUDO journalctl -u '$SERVICE_NAME' -f"
    else
        ssh "$SSH_HOST" "SUDO=''; [ \"\$(id -u)\" -ne 0 ] && SUDO=sudo; \$SUDO journalctl -u '$SERVICE_NAME' -n '$arg' --no-pager"
    fi
}

create_remote_backup() {
    ssh "$SSH_HOST" "bash -s" -- "$REMOTE_DIR" "$REMOTE_DB" "$REMOTE_BACKUP_DIR" <<'REMOTE_BK'
set -euo pipefail
REMOTE_DIR="$1"
REMOTE_DB="$2"
REMOTE_BACKUP_DIR="$3"
SUDO=""
if [[ "$(id -u)" -ne 0 ]]; then
    SUDO="sudo"
fi
$SUDO mkdir -p -m 0700 "$REMOTE_BACKUP_DIR"
DEST="$REMOTE_BACKUP_DIR/todo-$(date +%Y%m%d-%H%M%S).sqlite3"
$SUDO env TODO_DB="$REMOTE_DB" /usr/bin/python3 "$REMOTE_DIR/main.py" --backup "$DEST"
echo "$DEST"
REMOTE_BK
}

cmd_backup() {
    local remote_path
    remote_path="$(create_remote_backup | tail -n 1)"
    echo "Remote backup created: $SSH_HOST:$remote_path"
}

cmd_pull_backup() {
    local remote_path filename local_dest
    remote_path="$(create_remote_backup | tail -n 1)"
    filename="$(basename "$remote_path")"
    mkdir -p -m 0700 "$LOCAL_BACKUP_DIR"
    local_dest="$LOCAL_BACKUP_DIR/$filename"
    if ssh "$SSH_HOST" "test \"\$(id -u)\" -eq 0" >/dev/null 2>&1; then
        scp -q "$SSH_HOST:$remote_path" "$local_dest"
    else
        ssh "$SSH_HOST" "sudo cat '$remote_path'" > "$local_dest"
    fi
    chmod 0600 "$local_dest"
    python3 - "$local_dest" <<'PY'
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
try:
    assert con.execute("PRAGMA quick_check").fetchall() == [("ok",)]
finally:
    con.close()
PY
    echo "Local verified backup saved: $local_dest"
}

cmd_install_backup() {
    local svc="$ROOT_DIR/deploy/thought-todo-backup.service"
    local tmr="$ROOT_DIR/deploy/thought-todo-backup.timer"
    test -f "$svc" && test -f "$tmr" || { echo "Missing deploy/thought-todo-backup.* templates" >&2; exit 1; }
    {
        cat <<'HEADER'
set -euo pipefail
SUDO=""
if [[ "$(id -u)" -ne 0 ]]; then
    SUDO="sudo"
fi
$SUDO tee /etc/systemd/system/thought-todo-backup.service >/dev/null <<'__SVC__'
HEADER
        cat "$svc"
        cat <<'MID'
__SVC__
$SUDO tee /etc/systemd/system/thought-todo-backup.timer >/dev/null <<'__TMR__'
MID
        cat "$tmr"
        cat <<'FOOTER'
__TMR__
$SUDO systemctl daemon-reload
$SUDO systemctl enable --now thought-todo-backup.timer
$SUDO systemctl list-timers thought-todo-backup.timer --no-pager
FOOTER
    } | ssh "$SSH_HOST" "bash -s"
}

cmd_apk() {
    local install=0
    local out_path=""
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --install) install=1 ;;
            -h|--help) echo "Usage: scripts/ops.sh apk [--install] [output.apk]"; exit 0 ;;
            *) out_path="$1" ;;
        esac
        shift
    done

    local app_config="$ROOT_DIR/android/src/AppConfig.java"
    local keystore="${TODO_KEYSTORE:-$ROOT_DIR/android/.signing/apk.p12}"
    local pass_file="$ROOT_DIR/android/.signing/password"

    test -f "$app_config" || { echo "Missing $app_config (see README.md)." >&2; exit 1; }
    test -f "$keystore" || { echo "Missing keystore at $keystore." >&2; exit 1; }

    if [[ -z "${TODO_KEYSTORE_PASSWORD:-}" ]]; then
        test -f "$pass_file" || { echo "Set TODO_KEYSTORE_PASSWORD or provide $pass_file." >&2; exit 1; }
        TODO_KEYSTORE_PASSWORD="$(tr -d '\r\n' < "$pass_file")"
        export TODO_KEYSTORE_PASSWORD
    fi
    export TODO_KEYSTORE="$keystore"

    if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/javac" ]]; then
        local jbr
        jbr="$(ls -d "$HOME"/Library/Java/JavaVirtualMachines/jbr-17*/Contents/Home 2>/dev/null | head -n 1 || true)"
        if [[ -n "$jbr" && -x "$jbr/bin/javac" ]]; then
            export JAVA_HOME="$jbr"
        elif command -v /usr/libexec/java_home >/dev/null 2>&1; then
            JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || true)"
            export JAVA_HOME
        fi
    fi

    if [[ -z "$out_path" ]]; then
        local ver
        ver="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$ROOT_DIR/android/AndroidManifest.xml" | head -n 1)"
        mkdir -p "$ROOT_DIR/other"
        out_path="$ROOT_DIR/other/thought-todo-v${ver:-dev}.apk"
    fi

    echo "==> Building signed APK -> $out_path"
    "$ROOT_DIR/android/build.sh" "$out_path"

    if [[ "$install" -eq 1 ]]; then
        echo "==> Installing via adb..."
        adb install -r "$out_path"
    fi
}

case "${1:-}" in
    status) shift; cmd_status "$@" ;;
    logs) shift; cmd_logs "$@" ;;
    backup) shift; cmd_backup "$@" ;;
    pull-backup) shift; cmd_pull_backup "$@" ;;
    install-backup) shift; cmd_install_backup "$@" ;;
    apk) shift; cmd_apk "$@" ;;
    -h|--help|"") usage ;;
    *) echo "Unknown command: $1" >&2; usage >&2; exit 2 ;;
esac
