#!/usr/bin/env bash
# =============================================================================
# STEP 1 - one-time setup: split the tables into is_synced = false / true, true by day.
#
#   ./partition_setup.sh [--yes] [table ...]
#
# Without table names every table in PARTITION_TABLES is converted. Run it with BCAS stopped.
# Each table is converted in its own transaction: if one fails, it stays exactly as it was
# and the others still run. A converted table is skipped on the next run.
# =============================================================================
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

ASSUME_YES=false
TABLES=()
for arg in "$@"; do
    case "$arg" in
        --yes) ASSUME_YES=true ;;
        -h|--help) sed -n '2,11p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) TABLES+=("$arg") ;;
    esac
done
(( ${#TABLES[@]} )) || read -ra TABLES <<< "$PARTITION_TABLES"

start_logging partition_setup
validate_common
for t in "${TABLES[@]}"; do is_ident "$t" || die "invalid table name '$t'"; done
check_db_connection

exec 8>"$PARTITION_LOCK_FILE"
flock -n 8 || die "partition_maintenance.sh or another setup is running - try again later"

log INFO "database $PGDATABASE, schema $APP_SCHEMA, tables: ${TABLES[*]}"
psql_run -At -c "SELECT 1 FROM pg_namespace WHERE nspname = '$APP_SCHEMA'" | grep -q 1 \
    || die "schema $APP_SCHEMA does not exist"

confirm "Convert ${#TABLES[@]} table(s) in $PGDATABASE.$APP_SCHEMA? Stop BCAS first."

if is_true "$BACKUP_BEFORE_SETUP"; then
    log INFO "backup before the setup (BACKUP_BEFORE_SETUP=true)"
    BCAS_PARTITION_LOCK_HELD=1 "$SCRIPT_DIR/backup.sh" run || die "backup failed - nothing was changed"
fi

log INFO "installing functions into schema $MGMT_SCHEMA"
psql_run -f "$SCRIPT_DIR/sql/partition_functions.sql" >/dev/null
psql_run -c "CREATE SCHEMA IF NOT EXISTS $ARCHIVE_SCHEMA" >/dev/null

failed=0
for t in "${TABLES[@]}"; do
    log INFO "---- $t ----"
    if out=$(psql_run -At -F ' : ' \
            -c "SET lock_timeout = '$SETUP_LOCK_TIMEOUT'" \
            -c "SELECT step, detail FROM $MGMT_SCHEMA.convert_table('$APP_SCHEMA', '$t', '$SYNC_COLUMN',
                    '$DATE_COLUMN', $DAYS_AHEAD, $(today_sql))" 2>&1); then
        while IFS= read -r line; do log INFO "$t: $line"; done <<< "$out"
        if is_true "$DROP_OLD_TABLE_AFTER_SETUP" && ! grep -q '^skipped' <<< "$out"; then
            psql_run -c "DROP TABLE IF EXISTS $APP_SCHEMA.${t}_old" >/dev/null
            log INFO "$t: dropped ${t}_old (DROP_OLD_TABLE_AFTER_SETUP=true)"
        fi
    else
        failed=1
        while IFS= read -r line; do log ERROR "$t: $line"; done <<< "$out"
        log ERROR "$t: not converted, the table is unchanged"
    fi
done

psql_run -c "ANALYZE" >/dev/null
"$SCRIPT_DIR/partition_maintenance.sh" status

if (( failed )); then
    log ERROR "setup finished with errors"
    exit 1
fi
log INFO "setup finished. Next: start BCAS, check it, then ./partition_maintenance.sh install-cron"
