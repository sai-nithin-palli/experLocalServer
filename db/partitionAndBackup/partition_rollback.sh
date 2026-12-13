#!/usr/bin/env bash
# =============================================================================
# ROLLBACK - turn partitioned tables back into normal tables.
#
#   ./partition_rollback.sh [--yes] table [table ...]
#   ./partition_rollback.sh [--yes] --all
#
# Rebuilds each table with its original primary key, unique keys, foreign keys, indexes and
# identity column, copies every row still attached (unsynced + synced days + default) back,
# and drops the partitioned table. Run it with BCAS stopped.
# Days already detached into ARCHIVE_SCHEMA or dropped are NOT copied back.
# =============================================================================
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

ASSUME_YES=false
TABLES=()
for arg in "$@"; do
    case "$arg" in
        --yes) ASSUME_YES=true ;;
        --all) read -ra TABLES <<< "$PARTITION_TABLES" ;;
        -h|--help) sed -n '2,12p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) TABLES+=("$arg") ;;
    esac
done
(( ${#TABLES[@]} )) || { sed -n '2,12p' "${BASH_SOURCE[0]}"; exit 2; }

start_logging partition_rollback
validate_common
for t in "${TABLES[@]}"; do is_ident "$t" || die "invalid table name '$t'"; done
check_db_connection

exec 8>"$PARTITION_LOCK_FILE"
flock -n 8 || die "partition_maintenance.sh or the setup is running - try again later"

confirm "Turn ${TABLES[*]} back into normal tables in $PGDATABASE.$APP_SCHEMA? Stop BCAS first."

if is_true "$BACKUP_BEFORE_SETUP"; then
    log INFO "backup before the rollback (BACKUP_BEFORE_SETUP=true)"
    BCAS_PARTITION_LOCK_HELD=1 "$SCRIPT_DIR/backup.sh" run || die "backup failed - nothing was changed"
fi

failed=0
for t in "${TABLES[@]}"; do
    log INFO "---- $t ----"
    if out=$(psql_run -At -F ' : ' \
            -c "SET lock_timeout = '$SETUP_LOCK_TIMEOUT'" \
            -c "SELECT step, detail FROM $MGMT_SCHEMA.revert_table('$APP_SCHEMA', '$t')" 2>&1); then
        while IFS= read -r line; do log INFO "$t: $line"; done <<< "$out"
    else
        failed=1
        while IFS= read -r line; do log ERROR "$t: $line"; done <<< "$out"
        log ERROR "$t: not reverted, the table is unchanged"
    fi
done

if (( failed )); then
    log ERROR "rollback finished with errors"
    exit 1
fi
log INFO "rollback finished. Remove the cron line if no table is partitioned any more: ./partition_maintenance.sh remove-cron"
