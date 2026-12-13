#!/usr/bin/env bash
# =============================================================================
# BCAS synced-data deletion - command line wrapper
#
#   ./bcas_retention.sh install        create / upgrade schema bcas_retention (01)
#   ./bcas_retention.sh inspect        relation and size report, read only (00)
#   ./bcas_retention.sh convert --yes  one-time conversion of the 4 inbox tables (02) - STOP BCAS first
#   ./bcas_retention.sh run [--force]  daily job: create next days, delete expired days when due
#   ./bcas_retention.sh preview        what the next cleanup would remove
#   ./bcas_retention.sh status         partitions, settings, last actions
#   ./bcas_retention.sh set-retention <days> [table]   e.g. set-retention 40
#   ./bcas_retention.sh set-interval <days>            delete every x days
#   ./bcas_retention.sh rollback --yes undo the conversion (04) - STOP BCAS first
#   ./bcas_retention.sh install-cron | remove-cron
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONF_FILE="${BCAS_RETENTION_CONF:-$SCRIPT_DIR/bcas_retention.conf}"
CRON_TAG="# bcas_retention"

[[ -r "$CONF_FILE" ]] || { echo "ERROR: config not found: $CONF_FILE" >&2; exit 1; }
# shellcheck source=bcas_retention.conf
source "$CONF_FILE"

: "${PGHOST:=localhost}" "${PGPORT:=5432}" "${PGDATABASE:=postgres}" "${PGUSER:=postgres}"
: "${APP_SCHEMA:=public}" "${PG_BIN_DIR:=}" "${RETENTION_DAYS:=30}" "${FUTURE_DAYS:=3}"
: "${CRON_SCHEDULE:=10 0 * * *}" "${STATEMENT_TIMEOUT:=30min}" "${LOG_DIR:=$HOME/bcas_db_jobs/logs}"

# cron starts scripts with a very short PATH.
export PATH="${PG_BIN_DIR:+$PG_BIN_DIR:}/usr/local/bin:/usr/bin:/bin:$PATH"
export PGHOST PGPORT PGDATABASE PGUSER
export PGAPPNAME="bcas_retention"

log() { printf '%s [%-5s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$1" "${*:2}"; }
die() { log ERROR "$*"; exit 1; }

[[ "$APP_SCHEMA" =~ ^[a-z_][a-z0-9_]*$ ]] || die "APP_SCHEMA '$APP_SCHEMA' is not a plain lower-case name"
command -v psql >/dev/null || die "psql not found (set PG_BIN_DIR in $CONF_FILE)"

# -X: ignore ~/.psqlrc, -q: no command tags, ON_ERROR_STOP: first error stops and exits 3.
# psql only substitutes -v variables in SQL read from a file or stdin, not in -c.
psql_run() { psql -X -q -v ON_ERROR_STOP=1 -v app_schema="$APP_SCHEMA" "$@"; }

need_yes() {
    [[ "${1:-}" == "--yes" ]] || die "this changes table structure. Stop BCAS, take a backup, then run again with --yes"
}

is_int() { [[ "$1" =~ ^[0-9]+$ ]]; }

cmd="${1:-}"
shift || true

case "$cmd" in
    install)
        psql_run -f "$SCRIPT_DIR/01_install_retention_objects.sql"
        log INFO "bcas_retention objects installed"
        ;;
    inspect)
        psql_run -f "$SCRIPT_DIR/00_inspect_relations.sql"
        ;;
    convert)
        need_yes "${1:-}"
        is_int "$RETENTION_DAYS" && is_int "$FUTURE_DAYS" || die "RETENTION_DAYS / FUTURE_DAYS must be numbers"
        psql_run -v retention_days="$RETENTION_DAYS" -v future_days="$FUTURE_DAYS" \
                 -f "$SCRIPT_DIR/02_convert_inbox_tables.sql"
        log INFO "conversion finished"
        ;;
    run)
        force=false
        [[ "${1:-}" == "--force" ]] && force=true
        mkdir -p "$LOG_DIR"
        log INFO "maintenance start (force=$force)"
        # NOTICE lines from the procedure are the run report.
        psql -X -v ON_ERROR_STOP=1 <<SQL
SET client_min_messages = notice;
SET statement_timeout = '${STATEMENT_TIMEOUT}';
CALL bcas_retention.run_maintenance(p_force => ${force});
SQL
        log INFO "maintenance done"
        ;;
    preview)
        psql_run -c "SELECT * FROM bcas_retention.preview();"
        ;;
    status)
        psql_run -c "SELECT * FROM bcas_retention.settings;" \
                 -c "SELECT table_name, retention_days, future_days, max_days_per_run, enabled, converted_at FROM bcas_retention.managed_table ORDER BY 1;" \
                 -c "SELECT * FROM bcas_retention.status;" \
                 -c "SELECT * FROM bcas_retention.action_log ORDER BY log_id DESC LIMIT 20;"
        ;;
    set-retention)
        days="${1:-}"; table="${2:-}"
        is_int "$days" && (( days >= 1 )) || die "usage: set-retention <days> [table]"
        if [[ -n "$table" ]]; then
            [[ "$table" =~ ^[a-z_][a-z0-9_]*$ ]] || die "invalid table name '$table'"
            echo "UPDATE bcas_retention.managed_table SET retention_days = :days, updated_at = now() WHERE table_name = :'tbl' RETURNING table_name, retention_days;" \
                | psql_run -v days="$days" -v tbl="$table"
        else
            echo "UPDATE bcas_retention.managed_table SET retention_days = :days, updated_at = now() RETURNING table_name, retention_days;" \
                | psql_run -v days="$days"
        fi
        ;;
    set-interval)
        days="${1:-}"
        is_int "$days" && (( days >= 1 )) || die "usage: set-interval <days>"
        echo "UPDATE bcas_retention.settings SET run_every_days = :days, updated_at = now() WHERE id = 1 RETURNING run_every_days, last_cleanup_on;" \
            | psql_run -v days="$days"
        ;;
    rollback)
        need_yes "${1:-}"
        psql_run -f "$SCRIPT_DIR/04_rollback_inbox_tables.sql"
        log INFO "rollback finished"
        ;;
    install-cron)
        mkdir -p "$LOG_DIR"
        line="$CRON_SCHEDULE BCAS_RETENTION_CONF='$CONF_FILE' '$SCRIPT_DIR/bcas_retention.sh' run >> '$LOG_DIR/bcas_retention.log' 2>&1 $CRON_TAG"
        { crontab -l 2>/dev/null | grep -vF "$CRON_TAG" || true; echo "$line"; } | crontab -
        log INFO "cron installed: $line"
        ;;
    remove-cron)
        { crontab -l 2>/dev/null | grep -vF "$CRON_TAG" || true; } | crontab -
        log INFO "cron removed"
        ;;
    *)
        sed -n '3,17p' "$0" | sed 's/^# \{0,1\}//'
        exit 1
        ;;
esac
