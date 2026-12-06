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

ALLOW_DIRTY=0
SKIP_BACKUP=0
DRY_RUN=0

usage() {
    cat <<'EOF'
Usage: scripts/deploy-server.sh [options]

Deploy server/*.py from this repo to the production host safely:
  1. Run local unit tests (server/test_flow.py)
  2. Verify server/ has no uncommitted changes (unless --allow-dirty)
  3. Trigger a verified SQLite online backup on the server
  4. Rsync server/*.py to the server and restart systemd service
  5. Verify loopback /healthz and print recent logs on failure

Options:
  --dry-run        Run tests and preview rsync changes without touching the server
  --allow-dirty    Allow deploying uncommitted changes under server/
  --skip-backup    Skip the pre-deploy SQLite backup
  -h, --help       Show this help

Environment overrides (or place them in private/ops.env):
  TODO_SSH_HOST          SSH host alias (default: myserver)
  TODO_REMOTE_DIR        Remote server directory (default: /opt/thought-todo/server)
  TODO_REMOTE_DB         Remote SQLite path (default: /var/lib/thought-todo/todo.sqlite3)
  TODO_REMOTE_BACKUP_DIR Remote backup directory (default: /var/backups/thought-todo)
  TODO_SERVICE           systemd unit name (default: thought-todo)
  TODO_PORT              Loopback port (default: 8767)
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --dry-run) DRY_RUN=1 ;;
        --allow-dirty) ALLOW_DIRTY=1 ;;
        --skip-backup) SKIP_BACKUP=1 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
    shift
done

cd "$ROOT_DIR"

echo "==> 1/5 Running local backend tests..."
python3 "$ROOT_DIR/server/test_flow.py"

if [[ "$ALLOW_DIRTY" -eq 0 ]] && git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    dirty="$(git status --porcelain -- server/)"
    if [[ -n "$dirty" ]]; then
        echo "Refusing to deploy: uncommitted changes under server/:" >&2
        echo "$dirty" >&2
        echo "Commit first (recommended) or re-run with --allow-dirty." >&2
        exit 1
    fi
fi

commit_ref="untracked"
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    commit_ref="$(git rev-parse --short HEAD)"
fi
echo "==> 2/5 Target: $SSH_HOST:$REMOTE_DIR (commit: $commit_ref)"

rsync_args=(
    -avz
    --delete
    --chmod=Du=rwx,Dg=rx,Do=rx,Fu=rw,Fg=r,Fo=r
    --exclude='__pycache__/'
    --exclude='*.pyc'
    --exclude='test_*.py'
)

# Use sudo rsync automatically if remote user is not root and directory is not directly writable.
if ssh "$SSH_HOST" "test \"\$(id -u)\" -ne 0 && ! test -w '$REMOTE_DIR'" >/dev/null 2>&1; then
    rsync_args+=(--rsync-path="sudo rsync")
fi

if [[ "$DRY_RUN" -eq 1 ]]; then
    echo "==> Dry-run: previewing file sync..."
    rsync "${rsync_args[@]}" --dry-run "$ROOT_DIR/server/" "$SSH_HOST:$REMOTE_DIR/"
    echo "==> Dry-run complete (no remote changes made)."
    exit 0
fi

if [[ "$SKIP_BACKUP" -eq 0 ]]; then
    echo "==> 3/5 Creating pre-deploy SQLite backup on $SSH_HOST..."
    ssh "$SSH_HOST" "bash -s" -- "$REMOTE_DIR" "$REMOTE_DB" "$REMOTE_BACKUP_DIR" <<'REMOTE_BACKUP'
set -euo pipefail
REMOTE_DIR="$1"
REMOTE_DB="$2"
REMOTE_BACKUP_DIR="$3"
SUDO=""
if [[ "$(id -u)" -ne 0 ]]; then
    SUDO="sudo"
fi
if $SUDO test -f "$REMOTE_DB"; then
    $SUDO mkdir -p -m 0700 "$REMOTE_BACKUP_DIR"
    STAMP="$(date +%Y%m%d-%H%M%S)"
    DEST="$REMOTE_BACKUP_DIR/pre-deploy-${STAMP}.sqlite3"
    $SUDO env TODO_DB="$REMOTE_DB" /usr/bin/python3 "$REMOTE_DIR/main.py" --backup "$DEST"
    echo "    Backup saved: $DEST"
else
    echo "    Database not found at $REMOTE_DB, skipping pre-deploy backup."
fi
REMOTE_BACKUP
else
    echo "==> 3/5 Skipping pre-deploy backup (--skip-backup)."
fi

echo "==> 4/5 Syncing server/*.py to $SSH_HOST:$REMOTE_DIR..."
rsync "${rsync_args[@]}" "$ROOT_DIR/server/" "$SSH_HOST:$REMOTE_DIR/"

echo "==> 5/5 Restarting $SERVICE_NAME and checking /healthz..."
ssh "$SSH_HOST" "bash -s" -- "$SERVICE_NAME" "$SERVICE_PORT" <<'REMOTE_RESTART'
set -euo pipefail
SERVICE_NAME="$1"
SERVICE_PORT="$2"
SUDO=""
if [[ "$(id -u)" -ne 0 ]]; then
    SUDO="sudo"
fi
$SUDO systemctl restart "$SERVICE_NAME"
ok=0
for _ in $(seq 1 15); do
    if resp="$(curl -fsS "http://127.0.0.1:${SERVICE_PORT}/healthz" 2>/dev/null)" && [[ "$resp" == *"true"* ]]; then
        echo "    Health check passed: $resp"
        ok=1
        break
    fi
    sleep 0.5
done
if [[ "$ok" -ne 1 ]]; then
    echo "ERROR: $SERVICE_NAME failed health check!" >&2
    $SUDO systemctl status "$SERVICE_NAME" --no-pager || true
    $SUDO journalctl -u "$SERVICE_NAME" -n 30 --no-pager || true
    exit 1
fi
REMOTE_RESTART

echo "Deploy succeeded (commit $commit_ref)."
