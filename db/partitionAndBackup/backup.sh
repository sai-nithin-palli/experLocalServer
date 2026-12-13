#!/usr/bin/env bash
# =============================================================================
# BACKUP - logical (pg_dump of the BCAS schemas) or physical (pg_basebackup of the server).
#
#   ./backup.sh run                         take a backup now
#   ./backup.sh install-cron                add / replace the cron line (BACKUP_CRON_INTERVAL)
#   ./backup.sh remove-cron                 remove the cron line
#   ./backup.sh list                        list backups
#   ./backup.sh verify <backup folder>      check checksums and readability of one backup
#   ./backup.sh restore <backup folder> <new database name>
#                                           restore a logical backup into a NEW database
#
# A backup is written to <name>.inprogress and only renamed and marked BACKUP_SUCCESS after
# it was verified, so a half-written backup can never be mistaken for a good one.
# =============================================================================
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
SCRIPT_PATH="$SCRIPT_DIR/$(basename "${BASH_SOURCE[0]}")"

validate_backup() {
    [[ "$BACKUP_TYPE" == logical || "$BACKUP_TYPE" == physical ]] || die "BACKUP_TYPE must be logical or physical"
    is_int "$BACKUP_RETENTION_DAYS" || die "BACKUP_RETENTION_DAYS must be a number"
    is_int "$BACKUP_KEEP_MIN" && (( BACKUP_KEEP_MIN >= 1 )) || die "BACKUP_KEEP_MIN must be a number >= 1"
    is_int "$BACKUP_COMPRESS_LEVEL" && (( BACKUP_COMPRESS_LEVEL <= 9 )) || die "BACKUP_COMPRESS_LEVEL must be 0-9"
    is_int "$BACKUP_MIN_FREE_MB" || die "BACKUP_MIN_FREE_MB must be a number"
    [[ -n "$BACKUP_DIR" && "$BACKUP_DIR" != "/" ]] || die "BACKUP_DIR must be set and not /"
}

# Schemas in a logical backup: the app schema, plus archive and management schemas if present.
backup_schemas() {
    psql_run -At -c "SELECT nspname FROM pg_namespace
                     WHERE nspname IN ('$APP_SCHEMA', '$ARCHIVE_SCHEMA', '$MGMT_SCHEMA') ORDER BY 1"
}

verify_dir() {
    local dir="$1"
    [[ -f "$dir/BACKUP_SUCCESS" ]] || { log ERROR "$dir has no BACKUP_SUCCESS marker"; return 1; }
    (cd "$dir" && sha256sum --quiet -c SHA256SUMS) || { log ERROR "$dir: checksum mismatch"; return 1; }
    if [[ -f "$dir/database.dump" ]]; then
        pg_restore --list "$dir/database.dump" >/dev/null || { log ERROR "$dir: dump is not readable"; return 1; }
    elif [[ -d "$dir/base" ]]; then
        pg_verifybackup -n "$dir/base" >/dev/null || { log ERROR "$dir: pg_verifybackup failed"; return 1; }
    fi
    log INFO "verified: $dir"
}

cleanup_old() {
    local cutoff i=0 dir stamp
    cutoff=$(date -d "$BACKUP_RETENTION_DAYS days ago" +%Y%m%d_%H%M%S)
    # Newest first; the name contains the time, so a name sort is a time sort.
    while IFS= read -r dir; do
        [[ -f "$dir/BACKUP_SUCCESS" ]] || continue
        i=$((i + 1))
        stamp="${dir: -15}"
        if (( i <= BACKUP_KEEP_MIN )); then
            continue
        fi
        if [[ "$stamp" < "$cutoff" ]]; then
            rm -rf -- "$dir"
            log INFO "deleted old backup $dir (older than $BACKUP_RETENTION_DAYS days)"
        fi
    done < <(find "$BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d -regextype posix-extended \
                 -regex '.*/bcas_(logical|physical)_[0-9]{8}_[0-9]{6}' | sort -r)
}

cmd_run() {
    start_logging backup
    validate_common
    validate_backup
    check_db_connection

    exec 7>"$BACKUP_LOCK_FILE"
    flock -n 7 || die "another backup is running"
    # Wait for a running partition job so that no partition is detached in the middle of a dump.
    # partition_setup.sh / partition_rollback.sh call this script while they hold that lock.
    if [[ "${BCAS_PARTITION_LOCK_HELD:-0}" != 1 ]]; then
        exec 6>"$PARTITION_LOCK_FILE"
        flock -w 1800 6 || die "partition job still running after 30 minutes - backup not taken"
    fi

    mkdir -p "$BACKUP_DIR"
    chmod 700 "$BACKUP_DIR" 2>/dev/null || true

    # Leftovers of a crashed run (no other backup can be running: we hold the lock).
    local stale
    while IFS= read -r stale; do
        rm -rf -- "$stale"; log WARN "removed unfinished backup $stale"
    done < <(find "$BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d -name 'bcas_*.inprogress')

    local free_mb need_mb
    free_mb=$(df -Pm "$BACKUP_DIR" | awk 'NR==2 {print $4}')
    if [[ "$BACKUP_TYPE" == logical ]]; then
        need_mb=$(psql_run -At -c "SELECT COALESCE(sum(pg_total_relation_size(c.oid)), 0) / 1048576 / 2
                                   FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                                   WHERE n.nspname IN ('$APP_SCHEMA', '$ARCHIVE_SCHEMA', '$MGMT_SCHEMA') AND c.relkind = 'r'")
    else
        need_mb=$(psql_run -At -c "SELECT sum(pg_database_size(datname)) * 11 / 10 / 1048576 FROM pg_database")
    fi
    (( need_mb < BACKUP_MIN_FREE_MB )) && need_mb=$BACKUP_MIN_FREE_MB
    (( free_mb >= need_mb )) || die "only $free_mb MB free in $BACKUP_DIR, about $need_mb MB needed - backup not taken"

    local name dir work
    name="bcas_${BACKUP_TYPE}_$(date +%Y%m%d_%H%M%S)"
    dir="$BACKUP_DIR/$name"
    work="$dir.inprogress"
    mkdir -p "$work"
    log INFO "start $BACKUP_TYPE backup -> $dir (free $free_mb MB)"

    if [[ "$BACKUP_TYPE" == logical ]]; then
        local args=() s
        while IFS= read -r s; do [[ -n "$s" ]] && args+=(-n "$s"); done < <(backup_schemas)
        (( ${#args[@]} )) || die "schema $APP_SCHEMA not found"
        pg_dump -Fc -Z "$BACKUP_COMPRESS_LEVEL" "${args[@]}" -f "$work/database.dump" \
            || die "pg_dump failed - $work left for inspection"
        pg_restore --list "$work/database.dump" >/dev/null || die "dump is not readable - $work left for inspection"
        pg_dumpall --globals-only --no-role-passwords -f "$work/globals.sql" 2>/dev/null \
            || log WARN "roles not saved (pg_dumpall --globals-only needs more rights)"
    else
        pg_basebackup -D "$work/base" -Fp -Xs -c fast --no-password \
            || die "pg_basebackup failed - $work left for inspection"
        pg_verifybackup -n "$work/base" >/dev/null || die "pg_verifybackup failed - $work left for inspection"
    fi

    local f
    for f in $BACKUP_EXTRA_FILES; do
        [[ -e "$f" ]] || die "BACKUP_EXTRA_FILES: $f does not exist - backup not marked good"
        mkdir -p "$work/extra"
        cp -a --parents "$f" "$work/extra/" || die "could not copy $f"
    done

    {
        echo "type=$BACKUP_TYPE"
        echo "database=$PGDATABASE"
        echo "host=$PGHOST:$PGPORT"
        echo "schemas=$(backup_schemas | tr '\n' ' ')"
        echo "server_version=$(psql_run -At -c 'SHOW server_version')"
        echo "finished_at=$(date '+%Y-%m-%d %H:%M:%S %z')"
    } > "$work/BACKUP_INFO"
    (cd "$work" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
    touch "$work/BACKUP_SUCCESS"
    mv "$work" "$dir"
    chmod -R go-rwx "$dir" 2>/dev/null || true
    log INFO "backup OK: $dir ($(du -sh "$dir" | cut -f1))"

    local status=0
    if [[ -n "$BACKUP_REMOTE_TARGET" ]]; then
        if rsync -a "$dir" "$BACKUP_REMOTE_TARGET/"; then
            log INFO "copied to $BACKUP_REMOTE_TARGET"
        else
            status=1
            log ERROR "copy to $BACKUP_REMOTE_TARGET failed - the local backup is fine"
        fi
    fi

    cleanup_old
    return "$status"
}

cmd_list() {
    validate_backup
    local dir
    printf '%-40s %-8s %s\n' BACKUP SIZE STATE
    while IFS= read -r dir; do
        printf '%-40s %-8s %s\n' "$(basename "$dir")" "$(du -sh "$dir" | cut -f1)" \
            "$([[ -f "$dir/BACKUP_SUCCESS" ]] && echo good || echo 'NOT FINISHED')"
    done < <(find "$BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d -name 'bcas_*' 2>/dev/null | sort -r)
}

cmd_restore() {
    local dir="${1:-}" target="${2:-}"
    [[ -n "$dir" && -n "$target" ]] || die "usage: $0 restore <backup folder> <new database name>"
    is_ident "$target" || die "invalid database name '$target'"
    [[ "$target" != "$PGDATABASE" ]] || die "restore into the live database is not allowed - use a new database and compare first"
    [[ -f "$dir/database.dump" ]] || die "$dir is not a logical backup (for a physical backup follow the PITR steps in the guide)"
    verify_dir "$dir" || die "backup failed verification - not restored"
    psql_run -At -c "SELECT 1 FROM pg_database WHERE datname = '$target'" | grep -q 1 \
        && die "database $target already exists - choose a new name"
    createdb "$target" || die "createdb $target failed"
    [[ -f "$dir/globals.sql" ]] || log WARN "no globals.sql: the owner roles must already exist on this server"
    pg_restore -d "$target" --exit-on-error "$dir/database.dump" || die "pg_restore failed - check $target"
    log INFO "restored $dir into database $target. Compare it, then switch BCAS to it if needed."
}

case "${1:-}" in
    run)          cmd_run ;;
    install-cron) validate_backup; install_cron backup "$BACKUP_CRON_INTERVAL" "$SCRIPT_PATH" backup ;;
    remove-cron)  remove_cron backup ;;
    list)         cmd_list ;;
    verify)       [[ -n "${2:-}" ]] || die "usage: $0 verify <backup folder>"; verify_dir "$2" ;;
    restore)      cmd_restore "${2:-}" "${3:-}" ;;
    *)            sed -n '2,15p' "${BASH_SOURCE[0]}"; exit 2 ;;
esac
