#!/usr/bin/env bash
# =============================================================================
# Automatic test of the partition and backup scripts - uses a separate TEST database.
#
#   ./tests/run_tests.sh [test_database_name]      (default: bcas_partition_test)
#
# The test database is DROPPED and created again. It must not be the database in
# bcas_partition.conf. Needs a PostgreSQL superuser login (the PGUSER of the config).
# Backups, exports and logs of the test go to a temporary folder that is removed at the end.
# =============================================================================
set -uo pipefail

TEST_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BASE_DIR="$(dirname "$TEST_DIR")"
REPO_DB_DIR="$(dirname "$BASE_DIR")"
TEST_DB="${1:-bcas_partition_test}"
WORK="$(mktemp -d /tmp/bcas_partition_test.XXXXXX)"
CONF="$WORK/test.conf"
SCHEMA="bcas_test_v4"
PASS=0
FAIL=0

# Connection values from the real config (only host / port / user are used).
# shellcheck source=../bcas_partition.conf
source "$BASE_DIR/bcas_partition.conf"
[[ "$TEST_DB" != "$PGDATABASE" ]] || { echo "TEST_DB must differ from PGDATABASE ($PGDATABASE)"; exit 1; }
export PGHOST PGPORT PGUSER PGTZ="$DB_TIMEZONE"
[[ -n "${PG_BIN_DIR:-}" ]] && export PATH="$PG_BIN_DIR:$PATH"

q()  { psql -X -At -v ON_ERROR_STOP=1 -d "$TEST_DB" -c "$1" 2>&1; }
ok() { PASS=$((PASS + 1)); echo "  PASS  $1"; }
ko() { FAIL=$((FAIL + 1)); echo "  FAIL  $1"; }
check() {   # check <name> <expected> <actual>
    if [[ "$2" == "$3" ]]; then ok "$1"; else ko "$1 (expected [$2], got [$3])"; fi
}
section() { echo; echo "=== $* ==="; }

conf_set() { echo "$1=\"$2\"" >> "$CONF"; }
run_setup()   { BCAS_CONF="$CONF" "$BASE_DIR/partition_setup.sh" --yes "$@" > "$WORK/out.log" 2>&1; }
run_maint()   { BCAS_CONF="$CONF" "$BASE_DIR/partition_maintenance.sh" run > "$WORK/out.log" 2>&1; }
run_backup()  { BCAS_CONF="$CONF" "$BASE_DIR/backup.sh" "$@" > "$WORK/out.log" 2>&1; }
show_log()    { sed 's/^/        | /' "$WORK/out.log"; }

day()        { date -d "$BASE $1 days" +%F; }       # day -3  -> base date - 3
part()       { echo "${1}_synced_$(date -d "$BASE $2 days" +%Y%m%d)"; }
attached()   { q "SELECT count(*) FROM pg_inherits WHERE inhrelid = to_regclass('$SCHEMA.$1')"; }
archived()   { q "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                  WHERE n.nspname = '${SCHEMA}_archive' AND c.relname = '$1'"; }
stored_in()  { q "SELECT tableoid::regclass::text FROM $SCHEMA.$1 WHERE request_id = '$2'"; }

cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT

BASE=$(TZ="$DB_TIMEZONE" date +%F)
echo "Test database: $TEST_DB   base date: $BASE   work folder: $WORK"

# ---------------------------------------------------------------------------------------------
section "0. fresh test database with the BCAS schema and test data"
psql -X -q -d postgres -c "DROP DATABASE IF EXISTS $TEST_DB" -c "CREATE DATABASE $TEST_DB" || exit 1
psql -X -q -d postgres -c "DO \$\$BEGIN
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bcas_test_owner') THEN CREATE ROLE bcas_test_owner; END IF;
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bcas_test_reader') THEN CREATE ROLE bcas_test_reader; END IF;
    END\$\$"
q "CREATE SCHEMA $SCHEMA AUTHORIZATION bcas_test_owner" >/dev/null
PGOPTIONS="-c search_path=$SCHEMA" psql -X -q -v ON_ERROR_STOP=1 -d "$TEST_DB" \
    -f "$REPO_DB_DIR/setup_schema_validate.sql" >/dev/null || exit 1
psql -X -q -v ON_ERROR_STOP=1 -d "$TEST_DB" -v base_date="$BASE" -f "$TEST_DIR/load_test_data.sql" >/dev/null || exit 1
q "DO \$\$DECLARE r record; BEGIN
     FOR r IN SELECT tablename FROM pg_tables WHERE schemaname = '$SCHEMA' LOOP
       EXECUTE format('ALTER TABLE $SCHEMA.%I OWNER TO bcas_test_owner', r.tablename);
     END LOOP;
     GRANT SELECT ON $SCHEMA.sync_access_inbox_device TO bcas_test_reader;
   END\$\$" >/dev/null
# A table that another table points to: it must be refused by the setup.
q "CREATE TABLE $SCHEMA.fk_target (id bigint PRIMARY KEY, is_synced boolean NOT NULL, received_at timestamp NOT NULL);
   CREATE TABLE $SCHEMA.fk_child (id bigint PRIMARY KEY, target_id bigint REFERENCES $SCHEMA.fk_target(id))" >/dev/null
check "test rows loaded (12 days x 23 rows)" "276" "$(q "SELECT count(*) FROM $SCHEMA.sync_access_inbox_device")"

cp "$BASE_DIR/bcas_partition.conf" "$CONF"
conf_set PGDATABASE "$TEST_DB"
conf_set APP_SCHEMA "$SCHEMA"
conf_set ARCHIVE_SCHEMA "${SCHEMA}_archive"
conf_set BACKUP_DIR "$WORK/backups"
conf_set EXPORT_DIR "$WORK/exports"
conf_set LOG_DIR "$WORK/logs"
conf_set LOCK_DIR "$WORK"
conf_set BACKUP_MIN_FREE_MB "1"
conf_set RETENTION_DAYS "5"
conf_set DAYS_AHEAD "2"
conf_set TODAY_OVERRIDE "$BASE"

T=sync_access_inbox_device

# ---------------------------------------------------------------------------------------------
section "1. setup: refused cases leave the table unchanged"
BCAS_CONF="$CONF" "$BASE_DIR/partition_setup.sh" --yes fk_target > "$WORK/out.log" 2>&1
check "table with incoming foreign key is refused (exit 1)" "1" "$?"
check "fk_target is still a normal table" "r" "$(q "SELECT relkind FROM pg_class WHERE oid = '$SCHEMA.fk_target'::regclass")"
grep -q "other tables have foreign keys" "$WORK/out.log" && ok "error message names the foreign key" || ko "error message"
q "ALTER TABLE $SCHEMA.sync_inbox_central ALTER COLUMN is_synced DROP NOT NULL" >/dev/null
q "UPDATE $SCHEMA.sync_inbox_central SET is_synced = NULL WHERE request_id LIKE '%-R1'" >/dev/null
run_setup sync_inbox_central
check "NULL in is_synced is refused (exit 1)" "1" "$?"
q "UPDATE $SCHEMA.sync_inbox_central SET is_synced = false WHERE is_synced IS NULL;
   ALTER TABLE $SCHEMA.sync_inbox_central ALTER COLUMN is_synced SET NOT NULL" >/dev/null
q "DROP TABLE $SCHEMA.fk_child, $SCHEMA.fk_target" >/dev/null

# ---------------------------------------------------------------------------------------------
section "2. setup: convert the 4 tables (with a backup first)"
run_setup
rc=$?
check "partition_setup.sh exit code" "0" "$rc"
[[ $rc -eq 0 ]] || show_log
check "4 tables registered" "4" "$(q "SELECT count(*) FROM bcas_partition_mgmt.managed_table")"
[[ $(find "$WORK/backups" -maxdepth 2 -name BACKUP_SUCCESS | wc -l) -ge 1 ]] && ok "backup taken before setup" || ko "backup taken before setup"
for t in sync_inbox_central sync_inbox_device sync_access_inbox_device sync_heartbeat_inbox_device; do
    check "$t: rows copied" "$(q "SELECT count(*) FROM $SCHEMA.${t}_old")" "$(q "SELECT count(*) FROM $SCHEMA.$t")"
done
check "unsynced rows are in ${T}_unsynced" "36" "$(q "SELECT count(*) FROM $SCHEMA.${T}_unsynced")"
check "no unsynced row in the synced side" "0" "$(q "SELECT count(*) FROM $SCHEMA.${T}_synced WHERE NOT is_synced")"
check "12 data days + 2 days ahead = 14 day partitions" "14" \
      "$(q "SELECT count(*) - 1 FROM pg_inherits WHERE inhparent = '$SCHEMA.${T}_synced'::regclass")"
check "default partition is empty" "0" "$(q "SELECT count(*) FROM $SCHEMA.${T}_synced_default")"
check "a day partition holds its 20 synced rows" "20" "$(q "SELECT count(*) FROM $SCHEMA.$(part $T -3)")"
check "owner kept" "bcas_test_owner" "$(q "SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = '$SCHEMA.$T'::regclass")"
check "grant kept" "t" "$(q "SELECT has_table_privilege('bcas_test_reader', '$SCHEMA.$T', 'SELECT')")"
check "primary key contains the partition columns" "PRIMARY KEY (sync_id, is_synced, received_at)" \
      "$(q "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = '$SCHEMA.$T'::regclass AND contype = 'p'")"
check "foreign key to the payload store kept" "1" \
      "$(q "SELECT count(*) FROM pg_constraint WHERE conrelid = '$SCHEMA.$T'::regclass AND contype = 'f'")"
check "fetch index kept" "1" "$(q "SELECT count(*) FROM pg_indexes WHERE schemaname = '$SCHEMA' AND indexname = 'idx_${T}_fetch'")"

run_setup
check "running the setup again skips converted tables" "0" "$?"
grep -q "skipped" "$WORK/out.log" && ok "setup says 'skipped'" || ko "setup says 'skipped'"

# ---------------------------------------------------------------------------------------------
section "3. how rows move (the application view)"
q "INSERT INTO $SCHEMA.$T (entity_type, sync_type, processed, processing_status, received_at, is_synced, request_id, created_by, updated_by)
   VALUES ('ACCESS_LOG_SYNC', 1, false, 1, '$(day -2) 10:00', false, 'NEW-1', 'T', 'T')" >/dev/null
check "new row (is_synced = false) lands in _unsynced" "$SCHEMA.${T}_unsynced" "$(stored_in $T NEW-1)"
check "new sync_id continues after the old ones" "t" \
      "$(q "SELECT (SELECT sync_id FROM $SCHEMA.$T WHERE request_id = 'NEW-1') > (SELECT max(sync_id) FROM $SCHEMA.${T}_old)")"
q "UPDATE $SCHEMA.$T SET is_synced = true, processing_status = 3 WHERE request_id = 'NEW-1'" >/dev/null
check "synced -> moved to the day partition of its received_at" "$SCHEMA.$(part $T -2)" "$(stored_in $T NEW-1)"
q "UPDATE $SCHEMA.$T SET is_synced = false WHERE request_id = 'NEW-1'" >/dev/null
check "set back to false -> moved back to _unsynced" "$SCHEMA.${T}_unsynced" "$(stored_in $T NEW-1)"
q "UPDATE $SCHEMA.$T SET is_synced = true WHERE request_id = 'NEW-1'" >/dev/null
q "UPDATE $SCHEMA.$T SET received_at = '$(day -1) 09:00' WHERE request_id = 'NEW-1'" >/dev/null
check "received_at changed -> moved to the other day" "$SCHEMA.$(part $T -1)" "$(stored_in $T NEW-1)"
q "INSERT INTO $SCHEMA.$T (entity_type, sync_type, processed, processing_status, received_at, is_synced, request_id, created_by, updated_by)
   VALUES ('ACCESS_LOG_SYNC', 1, true, 3, '$(day 9) 10:00', true, 'FUTURE-1', 'T', 'T')" >/dev/null
check "synced row for a day without partition -> default" "$SCHEMA.${T}_synced_default" "$(stored_in $T FUTURE-1)"
out=$(q "INSERT INTO $SCHEMA.$T (entity_type, sync_type, processed, payload_id, received_at, is_synced, request_id, created_by, updated_by)
         VALUES ('ACCESS_LOG_SYNC', 1, false, 999999, now(), false, 'BADFK', 'T', 'T')")
grep -q "violates foreign key" <<< "$out" && ok "foreign key still enforced" || ko "foreign key still enforced: $out"
plan=$(q "EXPLAIN SELECT * FROM $SCHEMA.$T WHERE is_synced = false AND processing_status = 1 AND entity_type = 'ACCESS_LOG_SYNC' ORDER BY sync_id LIMIT 100")
if grep -q "${T}_unsynced" <<< "$plan" && ! grep -q "${T}_synced_" <<< "$plan"; then
    ok "scheduler query reads only _unsynced (partition pruning)"
else
    ko "scheduler query pruning: $plan"
fi

# ---------------------------------------------------------------------------------------------
section "4. maintenance: detach and drop old synced days (retention 5, grace 0)"
unsynced_before=$(q "SELECT count(*) FROM $SCHEMA.${T}_unsynced")
run_maint
rc=$?
check "maintenance exit code" "0" "$rc"
[[ $rc -eq 0 ]] || show_log
check "day -6 not attached" "0" "$(attached "$(part $T -6)")"
check "day -6 not in archive (dropped, grace 0)" "0" "$(archived "$(part $T -6)")"
check "day -11 dropped too" "0" "$(attached "$(part $T -11)")"
check "day -5 kept (exactly 5 days old)" "1" "$(attached "$(part $T -5)")"
check "unsynced rows of old days are never removed" "$unsynced_before" "$(q "SELECT count(*) FROM $SCHEMA.${T}_unsynced")"
check "FAILED rows of day -11 still there" "2" \
      "$(q "SELECT count(*) FROM $SCHEMA.$T WHERE request_id LIKE 'AL-$(date -d "$BASE -11 days" +%Y%m%d)-F%'")"
check "synced rows left = days -5..0 (6 x 20) + NEW-1 + FUTURE-1" "122" "$(q "SELECT count(*) FROM $SCHEMA.${T}_synced")"
check "drops written to the action log" "t" \
      "$(q "SELECT count(*) >= 6 FROM bcas_partition_mgmt.action_log WHERE table_name = '$T' AND action = 'dropped'")"
run_maint
check "second run the same day changes nothing" "0" "$?"

# ---------------------------------------------------------------------------------------------
section "5. late row: a row of a dropped day is synced afterwards"
late=$(q "SELECT request_id FROM $SCHEMA.$T WHERE request_id LIKE 'AL-$(date -d "$BASE -8 days" +%Y%m%d)-R%' LIMIT 1")
q "UPDATE $SCHEMA.$T SET is_synced = true, processing_status = 3 WHERE request_id = '$late'" >/dev/null
check "late synced row goes to the default partition" "$SCHEMA.${T}_synced_default" "$(stored_in $T "$late")"
run_maint
check "next run: late row moved to archive and dropped" "" "$(stored_in $T "$late")"
grep -q "late rows archived" "$WORK/out.log" && ok "log shows 'late rows archived'" || ko "log shows late rows"

# ---------------------------------------------------------------------------------------------
section "6. grace period: detach now, drop later (DROP_GRACE_DAYS=2)"
conf_set DROP_GRACE_DAYS "2"
conf_set TODAY_OVERRIDE "$(day 1)"
run_maint
check "day -5 detached into the archive" "0 1" "$(attached "$(part $T -5)") $(archived "$(part $T -5)")"
conf_set TODAY_OVERRIDE "$(day 2)"
run_maint
check "day -5 still archived during the grace days" "1" "$(archived "$(part $T -5)")"
conf_set TODAY_OVERRIDE "$(day 3)"
run_maint
check "day -5 dropped when grace is over" "0" "$(archived "$(part $T -5)")"
conf_set DROP_GRACE_DAYS "0"

# ---------------------------------------------------------------------------------------------
section "7. export before drop"
conf_set EXPORT_BEFORE_DROP "true"
conf_set TODAY_OVERRIDE "$(day 5)"
run_maint
check "maintenance with export exit code" "0" "$?"
f="$WORK/exports/${TEST_DB}_${SCHEMA}_archive_$(part $T -1).dump"
[[ -s "$f" ]] && pg_restore --list "$f" >/dev/null 2>&1 && ok "exported day -1 is a readable dump" || ko "export file $f"
check "day -1 dropped after the export" "0" "$(archived "$(part $T -1)")"
touch "$WORK/not_a_folder"
conf_set EXPORT_DIR "$WORK/not_a_folder/x"
conf_set TODAY_OVERRIDE "$(day 6)"
run_maint
check "export failure -> run reports error (exit 1)" "1" "$?"
check "export failure -> day 0 kept in archive, not dropped" "1" "$(archived "$(part $T 0)")"
conf_set EXPORT_DIR "$WORK/exports"
run_maint
check "export works again -> day 0 exported and dropped" "0" "$(archived "$(part $T 0)")"
conf_set EXPORT_BEFORE_DROP "false"

# ---------------------------------------------------------------------------------------------
section "8. missed runs, retention change, per-table retention"
conf_set TODAY_OVERRIDE "$(day 9)"
run_maint
check "row waiting in default for day +9 got its partition" "$SCHEMA.$(part $T 9)" "$(stored_in $T FUTURE-1)"
check "default partition empty again" "0" "$(q "SELECT count(*) FROM $SCHEMA.${T}_synced_default")"
check "days +7..+11 exist after a gap of 3 days" "5" \
      "$(q "SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
            WHERE i.inhparent = '$SCHEMA.${T}_synced'::regclass
              AND c.relname BETWEEN '$(part $T 7)' AND '$(part $T 11)'")"
conf_set RETENTION_OVERRIDES "sync_heartbeat_inbox_device=2"
run_maint
check "heartbeat keeps only 2 days back (+7 kept)" "1" "$(attached "$(part sync_heartbeat_inbox_device 7)")"
check "heartbeat day +6 dropped" "0" "$(attached "$(part sync_heartbeat_inbox_device 6)")"
check "access log keeps 5 days (day +4 kept)" "1" "$(attached "$(part $T 4)")"
conf_set RETENTION_OVERRIDES ""
conf_set RETENTION_DAYS "40"
run_maint
check "retention raised to 40: nothing more removed" "1" "$(attached "$(part $T 4)")"
conf_set RETENTION_DAYS "5"

# ---------------------------------------------------------------------------------------------
section "9. locks: busy table and overlapping runs"
conf_set TODAY_OVERRIDE "$(day 10)"
psql -X -q -d "$TEST_DB" -c "BEGIN; LOCK TABLE $SCHEMA.${T}_synced IN ACCESS SHARE MODE; SELECT pg_sleep(12); COMMIT;" >/dev/null 2>&1 &
sleep 2
conf_set LOCK_TIMEOUT "1s"
run_maint
check "busy table -> lock timeout, error, exit 1" "1" "$?"
check "busy table -> day +4 still attached (nothing half done)" "1" "$(attached "$(part $T 4)")"
wait
run_maint
check "after the lock is gone the run succeeds" "0" "$?"
check "day +4 now dropped" "0" "$(attached "$(part $T 4)")"
conf_set LOCK_TIMEOUT "5s"
( flock "$WORK/bcas_partition.lock" sleep 5 ) &
sleep 1
run_maint
check "second run while one is running -> skipped (exit 0)" "0" "$?"
grep -q "skipping" "$WORK/out.log" && ok "log says skipping" || ko "log says skipping"
wait
( flock "$WORK/bcas_backup.lock" sleep 5 ) &
sleep 1
run_maint
grep -q "backup.sh is running" "$WORK/out.log" && ok "run during a backup -> skipped" || ko "run during a backup"
wait

# ---------------------------------------------------------------------------------------------
section "10. backup: run, verify, retention, restore"
rm -rf "$WORK/backups"
mkdir -p "$WORK/backups/bcas_logical_20200101_010000" "$WORK/backups/bcas_logical_20200102_010000" \
         "$WORK/backups/bcas_logical_20990101_010000.inprogress"
touch "$WORK/backups/bcas_logical_20200101_010000/BACKUP_SUCCESS" "$WORK/backups/bcas_logical_20200102_010000/BACKUP_SUCCESS"
conf_set BACKUP_KEEP_MIN "2"
run_backup run
check "backup exit code" "0" "$?"
latest=$(find "$WORK/backups" -maxdepth 1 -type d -name 'bcas_logical_2*' ! -name '*2020*' ! -name '*.inprogress' | sort | tail -1)
[[ -f "$latest/BACKUP_SUCCESS" && -f "$latest/database.dump" && -f "$latest/SHA256SUMS" ]] \
    && ok "backup folder complete" || ko "backup folder $latest"
check "unfinished .inprogress folder removed" "0" "$(find "$WORK/backups" -name '*.inprogress' | wc -l)"
check "old backups deleted, newest 2 kept" "absent present" \
      "$([[ -d "$WORK/backups/bcas_logical_20200101_010000" ]] && echo present || echo absent) $([[ -d "$WORK/backups/bcas_logical_20200102_010000" ]] && echo present || echo absent)"
run_backup verify "$latest"
check "verify a good backup" "0" "$?"
echo "x" >> "$latest/BACKUP_INFO"
run_backup verify "$latest"
check "verify detects a changed file" "1" "$?"
sed -i '$ d' "$latest/BACKUP_INFO"
psql -X -q -d postgres -c "DROP DATABASE IF EXISTS ${TEST_DB}_restore" >/dev/null
run_backup restore "$latest" "${TEST_DB}_restore"
check "restore exit code" "0" "$?"
check "restored table has the same rows" "$(q "SELECT count(*) FROM $SCHEMA.$T")" \
      "$(psql -X -At -d "${TEST_DB}_restore" -c "SELECT count(*) FROM $SCHEMA.$T")"
check "restored table is still partitioned" "p" \
      "$(psql -X -At -d "${TEST_DB}_restore" -c "SELECT relkind FROM pg_class WHERE oid = '$SCHEMA.$T'::regclass")"
run_backup restore "$latest" "$TEST_DB"
check "restore into an existing database is refused" "1" "$?"
psql -X -q -d postgres -c "DROP DATABASE IF EXISTS ${TEST_DB}_restore" >/dev/null

# ---------------------------------------------------------------------------------------------
section "11. rollback one table"
rows_before=$(q "SELECT count(*) FROM $SCHEMA.$T")
BCAS_CONF="$CONF" "$BASE_DIR/partition_rollback.sh" --yes "$T" > "$WORK/out.log" 2>&1
rc=$?
check "rollback exit code" "0" "$rc"
[[ $rc -eq 0 ]] || show_log
check "table is a normal table again" "r" "$(q "SELECT relkind FROM pg_class WHERE oid = '$SCHEMA.$T'::regclass")"
check "all attached rows kept" "$rows_before" "$(q "SELECT count(*) FROM $SCHEMA.$T")"
check "original primary key back" "PRIMARY KEY (sync_id)" \
      "$(q "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = '$SCHEMA.$T'::regclass AND contype = 'p'")"
check "original unique key back" "UNIQUE (request_id, entity_type)" \
      "$(q "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = '$SCHEMA.$T'::regclass AND contype = 'u'")"
check "identity column back" "d" "$(q "SELECT attidentity FROM pg_attribute WHERE attrelid = '$SCHEMA.$T'::regclass AND attname = 'sync_id'")"
q "INSERT INTO $SCHEMA.$T (entity_type, sync_type, processed, received_at, is_synced, request_id, created_by, updated_by)
   VALUES ('ACCESS_LOG_SYNC', 1, false, now(), false, 'AFTER-ROLLBACK', 'T', 'T')" >/dev/null
check "insert after rollback works" "1" "$(q "SELECT count(*) FROM $SCHEMA.$T WHERE request_id = 'AFTER-ROLLBACK'")"
check "other tables stay partitioned" "3" "$(q "SELECT count(*) FROM bcas_partition_mgmt.managed_table")"

# ---------------------------------------------------------------------------------------------
section "12. cron lines"
if command -v crontab >/dev/null; then
    crontab -l > "$WORK/crontab.before" 2>/dev/null || true
    BCAS_CONF="$CONF" "$BASE_DIR/partition_maintenance.sh" install-cron >/dev/null
    BCAS_CONF="$CONF" "$BASE_DIR/backup.sh" install-cron >/dev/null
    check "two cron lines installed" "2" "$(crontab -l | grep -c 'bcas-db-job:')"
    BCAS_CONF="$CONF" "$BASE_DIR/partition_maintenance.sh" install-cron >/dev/null
    check "installing again replaces, no duplicate" "2" "$(crontab -l | grep -c 'bcas-db-job:')"
    crontab -l | grep -q "^30 0 \* \* \* .*partition_maintenance.sh\" run" && ok "interval from PARTITION_CRON_INTERVAL" || ko "cron interval"
    BCAS_CONF="$CONF" "$BASE_DIR/partition_maintenance.sh" remove-cron >/dev/null
    BCAS_CONF="$CONF" "$BASE_DIR/backup.sh" remove-cron >/dev/null
    check "cron lines removed" "0" "$(crontab -l 2>/dev/null | grep -c 'bcas-db-job:')"
    crontab "$WORK/crontab.before" 2>/dev/null || true
else
    echo "  SKIP  crontab not installed"
fi

echo
echo "=============================================="
echo "  PASSED: $PASS   FAILED: $FAIL"
echo "=============================================="
psql -X -q -d postgres -c "DROP DATABASE IF EXISTS $TEST_DB" >/dev/null
(( FAIL == 0 ))
