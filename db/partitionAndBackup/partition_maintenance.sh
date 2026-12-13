#!/usr/bin/env bash
# =============================================================================
# STEP 2 - regular job (cron): create the next days, detach old days, drop them.
#
#   ./partition_maintenance.sh run            one run now
#   ./partition_maintenance.sh install-cron   add / replace the cron line (PARTITION_CRON_INTERVAL)
#   ./partition_maintenance.sh remove-cron    remove the cron line
#   ./partition_maintenance.sh status         partitions, archived days, last actions
#
# One run, for every table in PARTITION_TABLES:
#   1. create today and the next DAYS_AHEAD day partitions
#   2. give a partition to rows waiting in the default partition (inside the retention)
#   3. DETACH synced days older than the retention into ARCHIVE_SCHEMA
#   4. move late rows (synced after their day was detached) into the archive
#   5. (EXPORT_BEFORE_DROP) export each archived day, then DROP archived days older than
#      retention + DROP_GRACE_DAYS
# =============================================================================
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
SCRIPT_PATH="$SCRIPT_DIR/$(basename "${BASH_SOURCE[0]}")"

export_day() {
    local day_table="$1" file="$EXPORT_DIR/${PGDATABASE}_${ARCHIVE_SCHEMA}_$1.dump"
    mkdir -p "$EXPORT_DIR"
    if [[ -s "$file" ]] && pg_restore --list "$file" >/dev/null 2>&1; then
        log INFO "export of $day_table already exists: $file"
        return 0
    fi
    pg_dump -Fc -t "$ARCHIVE_SCHEMA.$day_table" -f "$file.inprogress" \
        && pg_restore --list "$file.inprogress" >/dev/null \
        && mv "$file.inprogress" "$file" \
        && { log INFO "exported $ARCHIVE_SCHEMA.$day_table -> $file"; return 0; }
    rm -f "$file.inprogress"
    return 1
}

cmd_run() {
    start_logging partition_maintenance
    validate_common
    check_db_connection

    exec 8>"$PARTITION_LOCK_FILE"
    if ! flock -n 8; then
        log WARN "previous partition run (or setup) still active - skipping this run"
        return 0
    fi
    # DETACH needs a short exclusive lock that a running pg_dump would block: wait for the next run.
    if ! flock -n "$BACKUP_LOCK_FILE" true; then
        log WARN "backup.sh is running - skipping this run, the next run catches up"
        return 0
    fi

    local today failed=0 t retention out day_table drop_before rows
    today=$(today_date)
    log INFO "start: today=$today retention=$RETENTION_DAYS overrides='${RETENTION_OVERRIDES}' days_ahead=$DAYS_AHEAD grace=$DROP_GRACE_DAYS export=$EXPORT_BEFORE_DROP"

    for t in $PARTITION_TABLES; do
        retention=$(retention_for "$t")

        # Steps 1-4: create, rescue default rows, detach, archive late rows.
        if out=$(psql_run -At -F ' | ' \
                -c "SET lock_timeout = '$LOCK_TIMEOUT'" \
                -c "SELECT step, object_name, rows_affected FROM $MGMT_SCHEMA.maintain(
                        '$APP_SCHEMA', '$t', $retention, $DAYS_AHEAD, '$ARCHIVE_SCHEMA', $(today_sql))" 2>&1); then
            if [[ -z "$out" ]]; then
                log INFO "$t (retention $retention days): nothing to create or detach"
            else
                while IFS= read -r line; do log INFO "$t: $line"; done <<< "$out"
            fi
        else
            failed=1
            while IFS= read -r line; do log ERROR "$t: $line"; done <<< "$out"
            log ERROR "$t: skipped, the next run tries again"
            continue
        fi

        # Step 5: export (optional) and drop archived days.
        drop_before=$(psql_run -At -c "SELECT ($(today_sql) - $retention - $DROP_GRACE_DAYS)::text")
        while IFS= read -r day_table; do
            [[ -z "$day_table" ]] && continue
            if is_true "$EXPORT_BEFORE_DROP" && ! export_day "$day_table"; then
                failed=1
                log ERROR "$t: export of $day_table failed - NOT dropped, the next run tries again"
                continue
            fi
            if rows=$(psql_run -At -c "SET lock_timeout = '$LOCK_TIMEOUT'" \
                    -c "SELECT $MGMT_SCHEMA.drop_archived('$ARCHIVE_SCHEMA', '$APP_SCHEMA', '$t', '$day_table')" 2>&1); then
                log INFO "$t: dropped | $ARCHIVE_SCHEMA.$day_table | $rows"
            else
                failed=1
                log ERROR "$t: drop of $day_table failed: $rows"
            fi
        done < <(psql_run -At -c "SELECT table_name FROM $MGMT_SCHEMA.archived_days('$ARCHIVE_SCHEMA', '$t', '$drop_before')")
    done

    log INFO "end (status $failed)"
    return "$failed"
}

cmd_status() {
    validate_common
    check_db_connection
    local t
    for t in $PARTITION_TABLES; do
        echo "================ $APP_SCHEMA.$t (retention $(retention_for "$t") days) ================"
        if ! psql_run -At -c "SELECT 1 FROM $MGMT_SCHEMA.managed_table WHERE schema_name = '$APP_SCHEMA' AND table_name = '$t'" 2>/dev/null | grep -q 1; then
            echo "not partitioned (run partition_setup.sh)"
            continue
        fi
        psql_run -c "
            SELECT c.relname AS partition,
                   CASE WHEN c.relname LIKE '%\_unsynced' THEN 'is_synced = false'
                        WHEN c.relname LIKE '%\_default'  THEN 'synced, no day partition'
                        ELSE 'synced day' END AS holds,
                   (SELECT count(*) FROM $APP_SCHEMA.$t x WHERE x.tableoid = c.oid) AS rows,
                   pg_size_pretty(pg_total_relation_size(c.oid)) AS size
            FROM pg_partition_tree('$APP_SCHEMA.$t') p JOIN pg_class c ON c.oid = p.relid
            WHERE p.isleaf ORDER BY c.relname"
        psql_run -c "
            SELECT a.table_name AS archived_day_waiting_for_drop, a.day,
                   pg_size_pretty(pg_total_relation_size(format('%I.%I', '$ARCHIVE_SCHEMA', a.table_name)::regclass)) AS size
            FROM $MGMT_SCHEMA.archived_days('$ARCHIVE_SCHEMA', '$t', 'infinity') a"
    done
    echo "================ last 15 actions ================"
    psql_run -c "SELECT logged_at::timestamp(0) AS at, table_name, action, object_name, rows_affected
                 FROM $MGMT_SCHEMA.action_log ORDER BY log_id DESC LIMIT 15" 2>/dev/null || true
}

case "${1:-}" in
    run)          cmd_run ;;
    install-cron) validate_common; install_cron partition "$PARTITION_CRON_INTERVAL" "$SCRIPT_PATH" partition_maintenance ;;
    remove-cron)  remove_cron partition ;;
    status)       cmd_status ;;
    *)            sed -n '2,17p' "${BASH_SOURCE[0]}"; exit 2 ;;
esac
