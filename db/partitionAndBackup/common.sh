#!/usr/bin/env bash
# =============================================================================
# Shared helpers for the BCAS partition and backup scripts. Sourced, not run directly.
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONF_FILE="${BCAS_CONF:-$SCRIPT_DIR/bcas_partition.conf}"
MGMT_SCHEMA="bcas_partition_mgmt"

die()  { log ERROR "$*"; exit 1; }
log()  { printf '%s [%-5s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$1" "${*:2}"; }

[[ -r "$CONF_FILE" ]] || { echo "ERROR: config not found: $CONF_FILE" >&2; exit 1; }
# shellcheck source=bcas_partition.conf
source "$CONF_FILE"

# Defaults for anything missing in the config.
: "${PGHOST:=localhost}" "${PGPORT:=5432}" "${PGDATABASE:=postgres}" "${PGUSER:=postgres}"
: "${DB_TIMEZONE:=UTC}" "${PG_BIN_DIR:=}"
: "${APP_SCHEMA:?APP_SCHEMA missing in $CONF_FILE}"
: "${ARCHIVE_SCHEMA:=${APP_SCHEMA}_archive}"
: "${PARTITION_TABLES:?PARTITION_TABLES missing in $CONF_FILE}"
: "${SYNC_COLUMN:=is_synced}" "${DATE_COLUMN:=received_at}"
: "${RETENTION_DAYS:=30}" "${RETENTION_OVERRIDES:=}" "${DAYS_AHEAD:=3}" "${DROP_GRACE_DAYS:=0}"
: "${EXPORT_BEFORE_DROP:=false}" "${EXPORT_DIR:=/pgbackup/bcas/partition_exports}"
: "${PARTITION_CRON_INTERVAL:=30 0 * * *}" "${LOCK_TIMEOUT:=5s}" "${SETUP_LOCK_TIMEOUT:=30s}"
: "${BACKUP_BEFORE_SETUP:=true}" "${DROP_OLD_TABLE_AFTER_SETUP:=false}"
: "${BACKUP_TYPE:=logical}" "${BACKUP_DIR:=/pgbackup/bcas}" "${BACKUP_CRON_INTERVAL:=0 1 * * *}"
: "${BACKUP_RETENTION_DAYS:=7}" "${BACKUP_KEEP_MIN:=2}" "${BACKUP_COMPRESS_LEVEL:=6}"
: "${BACKUP_EXTRA_FILES:=}" "${BACKUP_REMOTE_TARGET:=}" "${BACKUP_MIN_FREE_MB:=1024}"
: "${LOG_DIR:=$HOME/bcas_db_jobs/logs}" "${LOCK_DIR:=/tmp}" "${TODAY_OVERRIDE:=}"

# cron starts scripts with a very short PATH.
export PATH="${PG_BIN_DIR:+$PG_BIN_DIR:}/usr/local/bin:/usr/bin:/bin:$PATH"
export PGHOST PGPORT PGDATABASE PGUSER
export PGTZ="$DB_TIMEZONE"
export PGAPPNAME="bcas_db_jobs"

BACKUP_LOCK_FILE="$LOCK_DIR/bcas_backup.lock"
PARTITION_LOCK_FILE="$LOCK_DIR/bcas_partition.lock"

is_int()   { [[ "$1" =~ ^[0-9]+$ ]]; }
is_ident() { [[ "$1" =~ ^[a-z_][a-z0-9_]*$ ]]; }
is_true()  { [[ "${1,,}" == "true" || "$1" == "1" || "${1,,}" == "yes" ]]; }

validate_common() {
    local t
    for t in "$APP_SCHEMA" "$ARCHIVE_SCHEMA" "$SYNC_COLUMN" "$DATE_COLUMN"; do
        is_ident "$t" || die "invalid name '$t' in config (lower-case letters, digits, _ only)"
    done
    for t in $PARTITION_TABLES; do
        is_ident "$t" || die "invalid table name '$t' in PARTITION_TABLES"
    done
    is_int "$RETENTION_DAYS" && (( RETENTION_DAYS >= 1 )) || die "RETENTION_DAYS must be a number >= 1"
    is_int "$DAYS_AHEAD"      || die "DAYS_AHEAD must be a number >= 0"
    is_int "$DROP_GRACE_DAYS" || die "DROP_GRACE_DAYS must be a number >= 0"
    [[ "$LOCK_TIMEOUT" =~ ^[0-9]+(ms|s|min)?$ ]]       || die "LOCK_TIMEOUT must look like 5s"
    [[ "$SETUP_LOCK_TIMEOUT" =~ ^[0-9]+(ms|s|min)?$ ]] || die "SETUP_LOCK_TIMEOUT must look like 30s"
    [[ -z "$TODAY_OVERRIDE" || "$TODAY_OVERRIDE" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] \
        || die "TODAY_OVERRIDE must be empty or YYYY-MM-DD"
    local entry
    for entry in $RETENTION_OVERRIDES; do
        [[ "$entry" =~ ^[a-z_][a-z0-9_]*=[0-9]+$ ]] && (( ${entry#*=} >= 1 )) \
            || die "bad RETENTION_OVERRIDES entry '$entry' (use table=days, days >= 1)"
    done
}

# Retention for one table: its override, otherwise RETENTION_DAYS.
retention_for() {
    local entry
    for entry in $RETENTION_OVERRIDES; do
        [[ "${entry%%=*}" == "$1" ]] && { echo "${entry#*=}"; return; }
    done
    echo "$RETENTION_DAYS"
}

today_sql() {
    if [[ -n "$TODAY_OVERRIDE" ]]; then echo "'$TODAY_OVERRIDE'::date"; else echo "current_date"; fi
}

today_date() {
    if [[ -n "$TODAY_OVERRIDE" ]]; then echo "$TODAY_OVERRIDE"; else TZ="$DB_TIMEZONE" date +%F; fi
}

psql_run() { psql -X -q -v ON_ERROR_STOP=1 "$@"; }

check_db_connection() {
    psql_run -At -c "SELECT 1" >/dev/null 2>&1 \
        || die "cannot connect to PostgreSQL as $PGUSER@$PGHOST:$PGPORT/$PGDATABASE"
    local ver
    ver=$(psql_run -At -c "SHOW server_version_num")
    (( ver >= 130000 )) || die "PostgreSQL 13 or newer is needed (found $ver)"
}

# Sends output to the log file too when run by hand; under cron the cron line appends to it.
start_logging() {
    mkdir -p "$LOG_DIR"
    if [[ -t 1 ]]; then
        exec > >(tee -a "$LOG_DIR/$1.log") 2>&1
    fi
}

# install_cron <marker> <cron interval> <script> <log name>
install_cron() {
    local marker="# bcas-db-job:$1" interval="$2" script="$3" logname="$4" fields line
    command -v crontab >/dev/null || die "crontab is not installed"
    read -ra fields <<< "$interval"
    [[ ${#fields[@]} -eq 5 || "$interval" =~ ^@(hourly|daily|weekly|monthly|yearly|annually|midnight)$ ]] \
        || die "cron interval '$interval' must have 5 fields, e.g. \"30 0 * * *\""
    mkdir -p "$LOG_DIR"
    line="$interval BCAS_CONF=\"$CONF_FILE\" \"$script\" run >> \"$LOG_DIR/$logname.log\" 2>&1 $marker"
    { crontab -l 2>/dev/null | grep -vF "$marker" || true; echo "$line"; } | crontab -
    echo "Cron installed for OS user $(id -un):"
    echo "  $line"
}

remove_cron() {
    local marker="# bcas-db-job:$1"
    command -v crontab >/dev/null || die "crontab is not installed"
    { crontab -l 2>/dev/null | grep -vF "$marker" || true; } | crontab -
    echo "Cron line '$1' removed for OS user $(id -un)."
}

confirm() {
    local answer
    [[ "${ASSUME_YES:-false}" == "true" ]] && return 0
    [[ -t 0 ]] || die "not interactive - add --yes to confirm"
    read -r -p "$1 [type yes]: " answer
    [[ "$answer" == "yes" ]] || die "cancelled"
}
