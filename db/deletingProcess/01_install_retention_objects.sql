-- =============================================================================
-- BCAS synced-data deletion: install / upgrade the retention objects
--
-- Creates schema bcas_retention with the settings, the list of managed tables, an action
-- log and the functions/procedures used by 02 (conversion), 04 (rollback) and the daily job.
-- Safe to run again at any time (CREATE IF NOT EXISTS / CREATE OR REPLACE). It does not
-- touch any application table.
--
--   psql -X -v ON_ERROR_STOP=1 -h <host> -U <user> -d <db> -f 01_install_retention_objects.sql
--
-- Layout that 02 builds for every managed inbox table <t>:
--
--   <t>                          PARTITION BY LIST (is_synced)
--   |-- <t>_unsynced             is_synced = false -> never dropped (rows still waiting for sync)
--   `-- <t>_synced               is_synced = true, PARTITION BY RANGE (received_at)
--       |-- <t>_synced_20261101  one partition per day
--       |-- <t>_synced_20261102
--       `-- <t>_synced_default   synced rows whose day has no partition (late sync, missed job)
--
-- When a synced day is older than retention_days, the job removes it together with the rows
-- that belong to it in the other tables (FK relations, see README.md section 2):
--   1. DETACH the day partition
--   2. DELETE the outbox rows of those inbox rows      (outbox.payload_id FK, outbox.entity_id)
--   3. DROP the detached day partition                  (no DELETE, no dead rows)
--   4. DELETE the payload rows no table points to any more (checked against every FK)
-- Each day is its own transaction: a failure leaves that day exactly as it was.
-- key_management is never touched.
-- =============================================================================

CREATE SCHEMA IF NOT EXISTS bcas_retention;

-- One row only. Shared settings for the job.
CREATE TABLE IF NOT EXISTS bcas_retention.settings (
    id              integer     PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    -- "Today" and the day boundaries. Must be the JVM time zone of BCAS, because received_at
    -- is a LocalDateTime written in that zone (timestamp without time zone).
    time_zone       text        NOT NULL DEFAULT 'Asia/Kolkata',
    -- The job runs every day (new day partitions must exist before midnight), but the
    -- deletion part only runs when this many days have passed since the last deletion.
    run_every_days  integer     NOT NULL DEFAULT 1 CHECK (run_every_days BETWEEN 1 AND 365),
    -- DETACH / DROP give up after this wait instead of blocking BCAS; next run tries again.
    lock_timeout    text        NOT NULL DEFAULT '5s',
    enabled         boolean     NOT NULL DEFAULT true,
    last_cleanup_on date,
    -- Testing only: pretend today is this date. Keep NULL in real use.
    today_override  date,
    updated_at      timestamptz NOT NULL DEFAULT now()
);
INSERT INTO bcas_retention.settings (id) VALUES (1) ON CONFLICT (id) DO NOTHING;

-- One row per inbox table that is (or will be) partitioned.
CREATE TABLE IF NOT EXISTS bcas_retention.managed_table (
    app_schema        text        NOT NULL,
    table_name        text        NOT NULL,
    -- The outbox that copies these inbox rows (entity_id = inbox sync_id) and the payload
    -- store both of them point to. See README.md section 2.
    outbox_table      text        NOT NULL,
    payload_table     text        NOT NULL,
    date_column       text        NOT NULL DEFAULT 'received_at',
    -- Synced days older than this are removed. Change any time; the next run uses it.
    retention_days    integer     NOT NULL DEFAULT 30 CHECK (retention_days BETWEEN 1 AND 3650),
    -- Day partitions created in advance so new rows never wait in the default partition.
    future_days       integer     NOT NULL DEFAULT 3 CHECK (future_days BETWEEN 1 AND 60),
    -- Caps the work of one run (e.g. after retention was lowered from 90 to 15).
    max_days_per_run  integer     NOT NULL DEFAULT 31 CHECK (max_days_per_run >= 1),
    enabled           boolean     NOT NULL DEFAULT true,
    -- Original PK / UNIQUE / FK definitions, saved by the conversion, used by the rollback.
    original_keys     jsonb,
    converted_at      timestamptz,
    updated_at        timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (app_schema, table_name)
);

-- Every create / detach / drop / delete is written here.
CREATE TABLE IF NOT EXISTS bcas_retention.action_log (
    log_id        bigserial   PRIMARY KEY,
    logged_at     timestamptz NOT NULL DEFAULT now(),
    table_name    text        NOT NULL,
    action        text        NOT NULL,
    object_name   text,
    rows_affected bigint,
    detail        text
);
CREATE INDEX IF NOT EXISTS idx_retention_action_log_time ON bcas_retention.action_log (logged_at);


-- -----------------------------------------------------------------------------
-- Helpers
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.today()
RETURNS date LANGUAGE sql STABLE
SET search_path = pg_catalog AS $$
    SELECT COALESCE(today_override, (now() AT TIME ZONE time_zone)::date)
    FROM bcas_retention.settings WHERE id = 1;
$$;

CREATE OR REPLACE FUNCTION bcas_retention.log_action(
    p_table text, p_action text, p_object text, p_rows bigint, p_detail text DEFAULT NULL)
RETURNS void LANGUAGE sql
SET search_path = pg_catalog AS $$
    INSERT INTO bcas_retention.action_log (table_name, action, object_name, rows_affected, detail)
    VALUES (p_table, p_action, p_object, p_rows, p_detail);
$$;

CREATE OR REPLACE FUNCTION bcas_retention.check_identifier(p_name text)
RETURNS void LANGUAGE plpgsql IMMUTABLE
SET search_path = pg_catalog AS $$
BEGIN
    IF p_name IS NULL OR p_name !~ '^[a-z_][a-z0-9_]*$' THEN
        RAISE EXCEPTION 'invalid name "%": lower-case letters, digits and _ only', p_name;
    END IF;
END $$;

CREATE OR REPLACE FUNCTION bcas_retention.day_partition_name(p_table text, p_day date)
RETURNS text LANGUAGE sql IMMUTABLE
SET search_path = pg_catalog AS $$
    SELECT p_table || '_synced_' || to_char(p_day, 'YYYYMMDD');
$$;

-- Comma-separated, quoted columns that can be copied (no dropped / generated columns).
CREATE OR REPLACE FUNCTION bcas_retention.copy_columns(p_rel regclass)
RETURNS text LANGUAGE sql STABLE
SET search_path = pg_catalog AS $$
    SELECT string_agg(quote_ident(attname), ', ' ORDER BY attnum)
    FROM pg_attribute
    WHERE attrelid = p_rel AND attnum > 0 AND NOT attisdropped AND attgenerated = '';
$$;

-- Day partitions that are attached right now (read from the catalog, so it can never drift).
CREATE OR REPLACE FUNCTION bcas_retention.attached_days(p_schema text, p_table text)
RETURNS TABLE (partition_name text, day date)
LANGUAGE sql STABLE
SET search_path = pg_catalog AS $$
    SELECT c.relname::text, to_date(right(c.relname, 8), 'YYYYMMDD')
    FROM pg_inherits i
    JOIN pg_class c ON c.oid = i.inhrelid
    WHERE i.inhparent = to_regclass(format('%I.%I', p_schema, p_table || '_synced'))
      AND c.relname ~ ('^' || p_table || '_synced_[0-9]{8}$')
    ORDER BY 2;
$$;


-- -----------------------------------------------------------------------------
-- create_day: creates the synced partition of one day.
-- Returns -1 if it already exists, otherwise the rows moved into it from the default
-- partition (PostgreSQL refuses to create a day while the default holds rows of that day,
-- so those rows are parked in a temp table and put back).
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.create_day(p_schema text, p_table text, p_date_col text, p_day date)
RETURNS bigint LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_part    text := bcas_retention.day_partition_name(p_table, p_day);
    v_default text := p_table || '_synced_default';
    v_owner   text;
    v_moved   bigint;
BEGIN
    IF EXISTS (SELECT 1 FROM bcas_retention.attached_days(p_schema, p_table) WHERE partition_name = v_part) THEN
        RETURN -1;
    END IF;
    IF to_regclass(format('%I.%I', p_schema, v_part)) IS NOT NULL THEN
        RAISE EXCEPTION 'table %.% exists but is not attached to %_synced - check it by hand',
            p_schema, v_part, p_table;
    END IF;

    SELECT pg_get_userbyid(relowner) INTO v_owner FROM pg_class
    WHERE oid = format('%I.%I', p_schema, p_table)::regclass;

    IF to_regclass('pg_temp.bcas_parked') IS NOT NULL THEN
        DROP TABLE pg_temp.bcas_parked;
    END IF;
    EXECUTE format('CREATE TEMP TABLE bcas_parked (LIKE %I.%I)', p_schema, v_default);
    EXECUTE format('WITH m AS (DELETE FROM %I.%I WHERE %I >= %L AND %I < %L RETURNING *)
                    INSERT INTO pg_temp.bcas_parked SELECT * FROM m',
                   p_schema, v_default, p_date_col, p_day, p_date_col, p_day + 1);
    GET DIAGNOSTICS v_moved = ROW_COUNT;

    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %I.%I FOR VALUES FROM (%L) TO (%L)',
                   p_schema, v_part, p_schema, p_table || '_synced', p_day, p_day + 1);
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, v_part, v_owner);

    IF v_moved > 0 THEN
        EXECUTE format('INSERT INTO %I.%I SELECT * FROM pg_temp.bcas_parked', p_schema, p_table);
    END IF;
    DROP TABLE pg_temp.bcas_parked;

    PERFORM bcas_retention.log_action(p_table, 'created', v_part, v_moved,
        CASE WHEN v_moved > 0 THEN 'rows moved in from the default partition' END);
    RETURN v_moved;
END $$;


-- -----------------------------------------------------------------------------
-- purge_related: deletes what belongs to the inbox rows listed in pg_temp.bcas_purge
-- (sync_id, entity_type, payload_id).
--   p_stage = 'outbox'  : outbox rows of those inbox rows (run BEFORE the inbox rows go)
--   p_stage = 'payload' : payload rows that NO table points to any more (run AFTER).
-- The payload check is built from pg_constraint, so every table with a FK to the payload
-- store is respected (sync_payload_store is shared by 2 inboxes and 2 outboxes).
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.purge_related(
    p_schema text, p_outbox text, p_payload text, p_stage text)
RETURNS bigint LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_rows       bigint;
    v_not_exists text;
    v_pk         text;
BEGIN
    IF p_stage = 'outbox' THEN
        -- payload_id is the real FK; entity_id + entity_type catches outbox rows without payload.
        EXECUTE format(
            'DELETE FROM %I.%I o
             WHERE o.payload_id IN (SELECT payload_id FROM pg_temp.bcas_purge WHERE payload_id IS NOT NULL)
                OR (o.entity_id, o.entity_type) IN (SELECT sync_id, entity_type FROM pg_temp.bcas_purge)',
            p_schema, p_outbox);
        GET DIAGNOSTICS v_rows = ROW_COUNT;
        RETURN v_rows;
    END IF;

    IF p_stage <> 'payload' THEN
        RAISE EXCEPTION 'unknown stage %', p_stage;
    END IF;

    SELECT a.attname INTO v_pk
    FROM pg_constraint c JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
    WHERE c.conrelid = format('%I.%I', p_schema, p_payload)::regclass AND c.contype = 'p';

    -- One NOT EXISTS per foreign key that points to the payload table. Partitions are skipped
    -- (their parent is checked), the parent covers every partition.
    SELECT string_agg(format('AND NOT EXISTS (SELECT 1 FROM %s r WHERE r.%I = p.%I)',
                             c.conrelid::regclass, a.attname, v_pk), ' ')
    INTO v_not_exists
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
    JOIN pg_class rc ON rc.oid = c.conrelid
    WHERE c.contype = 'f'
      AND c.confrelid = format('%I.%I', p_schema, p_payload)::regclass
      AND NOT rc.relispartition;

    EXECUTE format(
        'DELETE FROM %I.%I p
         WHERE p.%I IN (SELECT DISTINCT payload_id FROM pg_temp.bcas_purge WHERE payload_id IS NOT NULL) %s',
        p_schema, p_payload, v_pk, COALESCE(v_not_exists, ''));
    GET DIAGNOSTICS v_rows = ROW_COUNT;
    RETURN v_rows;
END $$;


-- -----------------------------------------------------------------------------
-- remove_day: detach + delete related rows + drop one expired synced day.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.remove_day(
    p_schema text, p_table text, p_outbox text, p_payload text, p_partition text)
RETURNS text LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_inbox   bigint;
    v_outbox  bigint;
    v_payload bigint;
BEGIN
    EXECUTE format('ALTER TABLE %I.%I DETACH PARTITION %I.%I',
                   p_schema, p_table || '_synced', p_schema, p_partition);

    IF to_regclass('pg_temp.bcas_purge') IS NOT NULL THEN
        DROP TABLE pg_temp.bcas_purge;
    END IF;
    CREATE TEMP TABLE bcas_purge (sync_id bigint, entity_type text, payload_id bigint);
    EXECUTE format('INSERT INTO pg_temp.bcas_purge SELECT sync_id, entity_type, payload_id FROM %I.%I',
                   p_schema, p_partition);
    GET DIAGNOSTICS v_inbox = ROW_COUNT;
    ANALYZE pg_temp.bcas_purge;

    v_outbox := bcas_retention.purge_related(p_schema, p_outbox, p_payload, 'outbox');
    EXECUTE format('DROP TABLE %I.%I', p_schema, p_partition);
    v_payload := bcas_retention.purge_related(p_schema, p_outbox, p_payload, 'payload');
    DROP TABLE pg_temp.bcas_purge;

    PERFORM bcas_retention.log_action(p_table, 'dropped', p_partition, v_inbox,
        format('outbox rows deleted %s, payload rows deleted %s', v_outbox, v_payload));
    RETURN format('%s: inbox %s, outbox %s, payload %s', p_partition, v_inbox, v_outbox, v_payload);
END $$;


-- -----------------------------------------------------------------------------
-- purge_default: rows in <t>_synced_default older than the cutoff (synced after their day
-- was already dropped, or the job did not run). Normal row DELETE - this partition is small.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.purge_default(
    p_schema text, p_table text, p_outbox text, p_payload text, p_date_col text, p_cutoff date)
RETURNS text LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_default text := p_table || '_synced_default';
    v_inbox   bigint;
    v_outbox  bigint;
    v_payload bigint;
BEGIN
    IF to_regclass('pg_temp.bcas_purge') IS NOT NULL THEN
        DROP TABLE pg_temp.bcas_purge;
    END IF;
    CREATE TEMP TABLE bcas_purge (sync_id bigint, entity_type text, payload_id bigint);
    EXECUTE format('INSERT INTO pg_temp.bcas_purge SELECT sync_id, entity_type, payload_id
                    FROM %I.%I WHERE %I < %L', p_schema, v_default, p_date_col, p_cutoff);
    GET DIAGNOSTICS v_inbox = ROW_COUNT;
    IF v_inbox = 0 THEN
        DROP TABLE pg_temp.bcas_purge;
        RETURN NULL;
    END IF;

    v_outbox := bcas_retention.purge_related(p_schema, p_outbox, p_payload, 'outbox');
    EXECUTE format('DELETE FROM %I.%I WHERE sync_id IN (SELECT sync_id FROM pg_temp.bcas_purge)',
                   p_schema, v_default);
    v_payload := bcas_retention.purge_related(p_schema, p_outbox, p_payload, 'payload');
    DROP TABLE pg_temp.bcas_purge;

    PERFORM bcas_retention.log_action(p_table, 'default purged', v_default, v_inbox,
        format('rows older than %s; outbox rows deleted %s, payload rows deleted %s', p_cutoff, v_outbox, v_payload));
    RETURN format('%s: inbox %s, outbox %s, payload %s', v_default, v_inbox, v_outbox, v_payload);
END $$;


-- -----------------------------------------------------------------------------
-- run_maintenance: the only thing cron calls.
--   1. every run : creates today .. today + future_days for every managed table
--   2. when due  : (run_every_days since the last cleanup, or p_force) removes synced days
--                  older than retention_days, then old rows of the default partition
-- Commits after every day, so a long cleanup never holds locks for long and a failure only
-- rolls back the day being processed. No SET clause on purpose: a procedure with SET
-- cannot COMMIT. Must be CALLed outside an explicit transaction (psql autocommit is fine).
-- -----------------------------------------------------------------------------
CREATE OR REPLACE PROCEDURE bcas_retention.run_maintenance(p_force boolean DEFAULT false)
LANGUAGE plpgsql AS $$
DECLARE
    v_set    bcas_retention.settings%ROWTYPE;
    v_cfg    bcas_retention.managed_table%ROWTYPE;
    v_today  date;
    v_cutoff date;
    v_day    record;
    v_rows   bigint;
    v_msg    text;
BEGIN
    SELECT * INTO v_set FROM bcas_retention.settings WHERE id = 1;
    IF NOT v_set.enabled THEN
        RAISE NOTICE 'retention maintenance is disabled (bcas_retention.settings.enabled = false)';
        RETURN;
    END IF;
    -- Session lock (not xact) because this procedure commits in between.
    IF NOT pg_catalog.pg_try_advisory_lock(pg_catalog.hashtext('bcas_retention.run_maintenance')) THEN
        RAISE NOTICE 'another maintenance run is active - skipping';
        RETURN;
    END IF;
    PERFORM pg_catalog.set_config('lock_timeout', v_set.lock_timeout, false);
    v_today := bcas_retention.today();
    RAISE NOTICE 'today = %, last cleanup = %, run every % day(s)', v_today, v_set.last_cleanup_on, v_set.run_every_days;

    -- 1. Partitions for today and the coming days (always, even when cleanup is not due).
    FOR v_cfg IN SELECT * FROM bcas_retention.managed_table
                 WHERE enabled AND converted_at IS NOT NULL ORDER BY table_name LOOP
        FOR v_day IN SELECT pg_catalog.generate_series(v_today, v_today + v_cfg.future_days, interval '1 day')::date AS d LOOP
            v_rows := bcas_retention.create_day(v_cfg.app_schema, v_cfg.table_name, v_cfg.date_column, v_day.d);
            IF v_rows >= 0 THEN
                RAISE NOTICE 'created %', bcas_retention.day_partition_name(v_cfg.table_name, v_day.d);
            END IF;
        END LOOP;
        COMMIT;
    END LOOP;

    -- 2. Cleanup, only when due.
    IF NOT p_force AND v_set.last_cleanup_on IS NOT NULL
       AND v_today - v_set.last_cleanup_on < v_set.run_every_days THEN
        RAISE NOTICE 'cleanup not due: next on %', v_set.last_cleanup_on + v_set.run_every_days;
        PERFORM pg_catalog.pg_advisory_unlock(pg_catalog.hashtext('bcas_retention.run_maintenance'));
        RETURN;
    END IF;

    FOR v_cfg IN SELECT * FROM bcas_retention.managed_table
                 WHERE enabled AND converted_at IS NOT NULL ORDER BY table_name LOOP
        v_cutoff := v_today - v_cfg.retention_days;
        RAISE NOTICE '%: retention % days, removing synced days before %', v_cfg.table_name, v_cfg.retention_days, v_cutoff;

        FOR v_day IN SELECT partition_name FROM bcas_retention.attached_days(v_cfg.app_schema, v_cfg.table_name)
                     WHERE day < v_cutoff ORDER BY day LIMIT v_cfg.max_days_per_run LOOP
            v_msg := bcas_retention.remove_day(v_cfg.app_schema, v_cfg.table_name, v_cfg.outbox_table,
                                               v_cfg.payload_table, v_day.partition_name);
            RAISE NOTICE 'removed %', v_msg;
            COMMIT;
        END LOOP;

        v_msg := bcas_retention.purge_default(v_cfg.app_schema, v_cfg.table_name, v_cfg.outbox_table,
                                              v_cfg.payload_table, v_cfg.date_column, v_cutoff);
        IF v_msg IS NOT NULL THEN
            RAISE NOTICE 'purged %', v_msg;
        END IF;
        COMMIT;
    END LOOP;

    UPDATE bcas_retention.settings SET last_cleanup_on = v_today, updated_at = now() WHERE id = 1;
    COMMIT;
    PERFORM pg_catalog.pg_advisory_unlock(pg_catalog.hashtext('bcas_retention.run_maintenance'));
    RAISE NOTICE 'maintenance finished';
END $$;


-- -----------------------------------------------------------------------------
-- preview: what the next cleanup would remove, with exact row counts. Read only.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.preview()
RETURNS TABLE (table_name text, retention_days int, cutoff date, object_name text, inbox_rows bigint)
LANGUAGE plpgsql STABLE
SET search_path = pg_catalog AS $$
DECLARE
    v_cfg record;
    v_day record;
BEGIN
    FOR v_cfg IN SELECT * FROM bcas_retention.managed_table
                 WHERE enabled AND converted_at IS NOT NULL ORDER BY managed_table.table_name LOOP
        table_name := v_cfg.table_name;
        retention_days := v_cfg.retention_days;
        cutoff := bcas_retention.today() - v_cfg.retention_days;
        FOR v_day IN SELECT a.partition_name FROM bcas_retention.attached_days(v_cfg.app_schema, v_cfg.table_name) a
                     WHERE a.day < cutoff ORDER BY a.day LIMIT v_cfg.max_days_per_run LOOP
            object_name := v_day.partition_name;
            EXECUTE format('SELECT count(*) FROM %I.%I', v_cfg.app_schema, v_day.partition_name) INTO inbox_rows;
            RETURN NEXT;
        END LOOP;
        object_name := v_cfg.table_name || '_synced_default (rows before cutoff)';
        EXECUTE format('SELECT count(*) FROM %I.%I WHERE %I < %L', v_cfg.app_schema,
                       v_cfg.table_name || '_synced_default', v_cfg.date_column, cutoff) INTO inbox_rows;
        RETURN NEXT;
    END LOOP;
END $$;


-- -----------------------------------------------------------------------------
-- status: every partition of every managed table with estimated rows and size.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE VIEW bcas_retention.status AS
SELECT m.table_name,
       c.relname                                   AS partition_name,
       pg_get_expr(c.relpartbound, c.oid)          AS bound,
       GREATEST(c.reltuples, 0)::bigint            AS est_rows,
       pg_size_pretty(pg_total_relation_size(c.oid)) AS size
FROM bcas_retention.managed_table m
JOIN pg_class root ON root.oid = to_regclass(format('%I.%I', m.app_schema, m.table_name))
JOIN LATERAL pg_partition_tree(root.oid) t ON t.isleaf
JOIN pg_class c ON c.oid = t.relid
ORDER BY m.table_name, c.relname;


-- =============================================================================
-- One-time conversion and rollback (called from 02 / 04)
-- =============================================================================

-- Copies table privileges (owner is handled separately).
CREATE OR REPLACE FUNCTION bcas_retention.copy_grants(p_from regclass, p_to regclass)
RETURNS void LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    r record;
BEGIN
    FOR r IN
        SELECT a.privilege_type, a.is_grantable,
               CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE quote_ident(pg_get_userbyid(a.grantee)) END AS grantee
        FROM pg_class c, aclexplode(c.relacl) a
        WHERE c.oid = p_from AND a.grantee <> c.relowner
    LOOP
        EXECUTE format('GRANT %s ON %s TO %s%s', r.privilege_type, p_to, r.grantee,
                       CASE WHEN r.is_grantable THEN ' WITH GRANT OPTION' ELSE '' END);
    END LOOP;
END $$;


-- -----------------------------------------------------------------------------
-- convert_table: turns one inbox table into the is_synced / day layout. One transaction:
-- on any error the table is left exactly as it was. The original is kept as <t>_old
-- (a frozen copy without foreign keys) until you drop it.
-- Stop BCAS before running it (it locks the table and copies every row).
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.convert_table(p_schema text, p_table text)
RETURNS TABLE (step text, detail text)
LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_cfg     bcas_retention.managed_table%ROWTYPE;
    v_rel     regclass;
    v_new     regclass;
    v_old     text := p_table || '_old';
    v_qold    text;
    v_owner   text;
    v_keys    jsonb;
    v_idx     jsonb;
    v_problem text;
    v_seq     text;
    v_ident   char;
    v_next    bigint;
    v_n_old   bigint;
    v_n_new   bigint;
    v_cols    text;
    v_keycols text;
    v_days    int := 0;
    v_i       int := 0;
    r         record;
BEGIN
    PERFORM bcas_retention.check_identifier(p_schema);
    PERFORM bcas_retention.check_identifier(p_table);
    SELECT * INTO v_cfg FROM bcas_retention.managed_table WHERE app_schema = p_schema AND table_name = p_table;
    IF NOT FOUND THEN
        RAISE EXCEPTION '%.% is not in bcas_retention.managed_table - add it first', p_schema, p_table;
    END IF;

    v_rel := to_regclass(format('%I.%I', p_schema, p_table));
    IF v_rel IS NULL THEN
        RAISE EXCEPTION 'table %.% does not exist', p_schema, p_table;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_partitioned_table WHERE partrelid = v_rel) THEN
        step := 'skipped'; detail := p_table || ' is already partitioned'; RETURN NEXT; RETURN;
    END IF;
    IF length(p_table) > 47 THEN
        RAISE EXCEPTION 'table name % is longer than 47 characters; day partition names would exceed 63', p_table;
    END IF;
    IF to_regclass(format('%I.%I', p_schema, v_old)) IS NOT NULL THEN
        RAISE EXCEPTION '%.% already exists (from an earlier run) - drop or rename it first', p_schema, v_old;
    END IF;

    -- ---- Checks: anything that cannot be moved safely stops the conversion ----
    FOR r IN SELECT unnest(ARRAY['sync_id', 'entity_type', 'payload_id', 'is_synced', v_cfg.date_column]) AS col LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = v_rel AND attname = r.col AND NOT attisdropped) THEN
            RAISE EXCEPTION 'column %.% is missing', p_table, r.col;
        END IF;
    END LOOP;
    EXECUTE format('SELECT count(*) FROM %s WHERE is_synced IS NULL OR %I IS NULL', v_rel, v_cfg.date_column)
        INTO v_n_old;
    IF v_n_old > 0 THEN
        RAISE EXCEPTION '% rows of % have NULL in is_synced or % - fix them first', v_n_old, p_table, v_cfg.date_column;
    END IF;
    -- A foreign key cannot point to a partitioned table unless it includes the partition columns.
    SELECT string_agg(format('%s.%s', conrelid::regclass, conname), ', ') INTO v_problem
    FROM pg_constraint WHERE confrelid = v_rel AND contype = 'f';
    IF v_problem IS NOT NULL THEN
        RAISE EXCEPTION 'other tables have foreign keys to %: % - not supported', p_table, v_problem;
    END IF;
    SELECT string_agg(DISTINCT rw.ev_class::regclass::text, ', ') INTO v_problem
    FROM pg_depend d JOIN pg_rewrite rw ON rw.oid = d.objid
    WHERE d.classid = 'pg_rewrite'::regclass AND d.refobjid = v_rel AND rw.ev_class <> v_rel;
    IF v_problem IS NOT NULL THEN
        RAISE EXCEPTION 'views use %: % - drop them first and create them again afterwards', p_table, v_problem;
    END IF;
    SELECT string_agg(tgname, ', ') INTO v_problem FROM pg_trigger WHERE tgrelid = v_rel AND NOT tgisinternal;
    IF v_problem IS NOT NULL THEN
        RAISE EXCEPTION 'triggers on %: % - drop them first and create them again afterwards', p_table, v_problem;
    END IF;

    -- ---- Save the original definitions (rebuild + rollback) ----
    SELECT pg_get_userbyid(relowner) INTO v_owner FROM pg_class WHERE oid = v_rel;
    SELECT COALESCE(jsonb_agg(jsonb_build_object(
               'name', c.conname, 'type', c.contype, 'def', pg_get_constraintdef(c.oid),
               'columns', (SELECT jsonb_agg(a.attname ORDER BY k.ord)
                           FROM unnest(c.conkey) WITH ORDINALITY k(attnum, ord)
                           JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum))
           ORDER BY c.contype, c.conname), '[]')
    INTO v_keys
    FROM pg_constraint c WHERE c.conrelid = v_rel AND c.contype IN ('p', 'u', 'f');
    SELECT COALESCE(jsonb_agg(jsonb_build_object('name', ic.relname, 'def', pg_get_indexdef(i.indexrelid))), '[]')
    INTO v_idx
    FROM pg_index i JOIN pg_class ic ON ic.oid = i.indexrelid
    WHERE i.indrelid = v_rel AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid);

    EXECUTE format('LOCK TABLE %s IN ACCESS EXCLUSIVE MODE', v_rel);

    -- ---- 1. Keep the old table as <t>_old and free the index / sequence names ----
    EXECUTE format('ALTER TABLE %s RENAME TO %I', v_rel, v_old);
    v_qold := format('%I.%I', p_schema, v_old);
    FOR r IN SELECT conname FROM pg_constraint WHERE conrelid = v_rel AND contype IN ('p', 'u') LOOP
        EXECUTE format('ALTER TABLE %s RENAME CONSTRAINT %I TO %I', v_qold, r.conname, left(r.conname, 59) || '_old');
    END LOOP;
    FOR r IN SELECT ic.relname FROM pg_index i JOIN pg_class ic ON ic.oid = i.indexrelid
             WHERE i.indrelid = v_rel AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid) LOOP
        EXECUTE format('ALTER INDEX %I.%I RENAME TO %I', p_schema, r.relname, left(r.relname, 59) || '_old');
    END LOOP;
    step := 'renamed'; detail := format('%s -> %s', p_table, v_old); RETURN NEXT;

    -- ---- 2. New parent: same columns, defaults, NOT NULL and CHECKs ----
    EXECUTE format('CREATE TABLE %I.%I (LIKE %s INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING STORAGE
                    INCLUDING COMMENTS) PARTITION BY LIST (is_synced)', p_schema, p_table, v_qold);
    v_new := format('%I.%I', p_schema, p_table)::regclass;
    EXECUTE format('ALTER TABLE %s OWNER TO %I', v_new, v_owner);
    PERFORM bcas_retention.copy_grants(v_qold::regclass, v_new);

    -- sync_id: Hibernate created it as IDENTITY (or bigserial). The new table uses a normal
    -- sequence default with the same name, numbering continues after the old values.
    SELECT attidentity INTO v_ident FROM pg_attribute WHERE attrelid = v_qold::regclass AND attname = 'sync_id';
    v_seq := pg_get_serial_sequence(v_qold, 'sync_id');
    IF v_seq IS NOT NULL THEN
        EXECUTE format('SELECT GREATEST(COALESCE(max(sync_id), 0), (SELECT last_value FROM %s)) + 1 FROM %s', v_seq, v_qold)
            INTO v_next;
    ELSE
        EXECUTE format('SELECT COALESCE(max(sync_id), 0) + 1 FROM %s', v_qold) INTO v_next;
    END IF;
    IF v_ident IN ('a', 'd') THEN
        EXECUTE format('ALTER TABLE %s ALTER COLUMN sync_id DROP IDENTITY', v_qold);   -- frees <t>_sync_id_seq
        v_seq := NULL;
    END IF;
    IF v_seq IS NULL THEN
        v_seq := format('%I.%I', p_schema, p_table || '_sync_id_seq');
        EXECUTE format('CREATE SEQUENCE %s', v_seq);
        EXECUTE format('ALTER SEQUENCE %s OWNER TO %I', v_seq, v_owner);
    END IF;
    PERFORM setval(v_seq, v_next, false);
    EXECUTE format('ALTER TABLE %s ALTER COLUMN sync_id SET DEFAULT nextval(%L)', v_new, v_seq);
    EXECUTE format('ALTER TABLE %s ALTER COLUMN sync_id DROP DEFAULT', v_qold);
    EXECUTE format('ALTER SEQUENCE %s OWNED BY %s.sync_id', v_seq, v_new);
    FOR r IN SELECT DISTINCT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE quote_ident(pg_get_userbyid(a.grantee)) END AS g
             FROM pg_class c, aclexplode(c.relacl) a
             WHERE c.oid = v_new AND a.privilege_type = 'INSERT' AND a.grantee <> c.relowner LOOP
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %s TO %s', v_seq, r.g);
    END LOOP;
    step := 'sequence'; detail := format('sync_id uses %s, next value %s', v_seq, v_next); RETURN NEXT;

    -- ---- 3. Keys ----
    -- PRIMARY KEY must contain the partition columns: (sync_id, is_synced, <date>).
    -- UNIQUE (request_id, entity_type) cannot be global any more; it is kept on the unsynced
    -- partition (where new requests arrive) - see README.md section 5.
    -- Foreign keys move from <t>_old to the new parent (same name), so the payload FK stays.
    FOR r IN SELECT * FROM jsonb_to_recordset(v_keys) AS x(name text, type text, def text, columns jsonb) LOOP
        IF r.type = 'p' THEN
            SELECT string_agg(quote_ident(c), ', ') INTO v_keycols
            FROM (SELECT jsonb_array_elements_text(r.columns) AS c
                  UNION ALL SELECT 'is_synced' WHERE NOT r.columns ? 'is_synced'
                  UNION ALL SELECT v_cfg.date_column WHERE NOT r.columns ? v_cfg.date_column) k;
            EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I PRIMARY KEY (%s)', v_new, r.name, v_keycols);
            step := 'primary key'; detail := format('%s (%s)', r.name, v_keycols);
        ELSIF r.type = 'f' THEN
            EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', v_qold, r.name);
            EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I %s', v_new, r.name, r.def);
            step := 'foreign key'; detail := format('%s %s (moved from %s)', r.name, r.def, v_old);
        ELSE
            CONTINUE;  -- unique: handled after the partitions exist
        END IF;
        RETURN NEXT;
    END LOOP;

    FOR r IN SELECT * FROM jsonb_to_recordset(v_idx) AS x(name text, def text) LOOP
        EXECUTE r.def;
        step := 'index'; detail := r.name; RETURN NEXT;
    END LOOP;
    -- PostgreSQL does not index FK columns; the payload check and the scheduler need these.
    EXECUTE format('CREATE INDEX IF NOT EXISTS %I ON %s (payload_id)', p_table || '_payload_id_idx', v_new);

    -- ---- 4. Partitions ----
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %s FOR VALUES IN (false)', p_schema, p_table || '_unsynced', v_new);
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %s FOR VALUES IN (true) PARTITION BY RANGE (%I)',
                   p_schema, p_table || '_synced', v_new, v_cfg.date_column);
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %I.%I DEFAULT',
                   p_schema, p_table || '_synced_default', p_schema, p_table || '_synced');
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, p_table || '_unsynced', v_owner);
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, p_table || '_synced', v_owner);
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, p_table || '_synced_default', v_owner);

    FOR r IN SELECT * FROM jsonb_to_recordset(v_keys) AS x(name text, type text, def text, columns jsonb)
             WHERE type = 'u' LOOP
        v_i := v_i + 1;
        SELECT string_agg(quote_ident(c), ', ') INTO v_keycols FROM jsonb_array_elements_text(r.columns) c;
        EXECUTE format('CREATE UNIQUE INDEX %I ON %I.%I (%s)',
                       left(p_table, 50) || '_unsynced_uk' || v_i, p_schema, p_table || '_unsynced', v_keycols);
        step := 'unique'; detail := format('(%s) on %s_unsynced', v_keycols, p_table); RETURN NEXT;
    END LOOP;

    -- One day partition for every day that has synced rows, plus today and the days ahead.
    -- Days older than the retention are created too; the first maintenance run drops them.
    FOR r IN EXECUTE format(
        'SELECT DISTINCT (%I)::date AS day FROM %s WHERE is_synced
         UNION SELECT generate_series(%L::date, %L::date, interval ''1 day'')::date ORDER BY 1',
        v_cfg.date_column, v_qold, bcas_retention.today(), bcas_retention.today() + v_cfg.future_days)
    LOOP
        PERFORM bcas_retention.create_day(p_schema, p_table, v_cfg.date_column, r.day);
        v_days := v_days + 1;
    END LOOP;
    step := 'partitions'; detail := format('%s_unsynced, %s_synced with %s days + default', p_table, p_table, v_days);
    RETURN NEXT;

    -- ---- 5. Copy the rows; each row lands in its own partition ----
    v_cols := bcas_retention.copy_columns(v_qold::regclass);
    EXECUTE format('INSERT INTO %s (%s) SELECT %s FROM %s', v_new, v_cols, v_cols, v_qold);
    GET DIAGNOSTICS v_n_new = ROW_COUNT;
    EXECUTE format('SELECT count(*) FROM %s', v_qold) INTO v_n_old;
    IF v_n_new <> v_n_old THEN
        RAISE EXCEPTION 'row count mismatch: old % / new % - nothing was changed', v_n_old, v_n_new;
    END IF;
    EXECUTE format('ANALYZE %s', v_new);

    UPDATE bcas_retention.managed_table
    SET original_keys = jsonb_build_object('keys', v_keys, 'indexes', v_idx), converted_at = now(), updated_at = now()
    WHERE app_schema = p_schema AND table_name = p_table;
    PERFORM bcas_retention.log_action(p_table, 'converted', p_table, v_n_new, format('original kept as %s', v_old));
    step := 'copied'; detail := format('%s rows (old table %s rows)', v_n_new, v_n_old); RETURN NEXT;
END $$;


-- -----------------------------------------------------------------------------
-- revert_table: turns a converted table back into one normal table with every row it has
-- now (rows already dropped by the retention do not come back). Restores the original
-- PRIMARY KEY, UNIQUE and FOREIGN KEY constraints by their original names.
-- Stop BCAS before running it.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_retention.revert_table(p_schema text, p_table text)
RETURNS TABLE (step text, detail text)
LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_cfg   bcas_retention.managed_table%ROWTYPE;
    v_rel   regclass;
    v_tmp   text := left(p_table, 50) || '_reverting';
    v_owner text;
    v_seq   text;
    v_cols  text;
    v_n     bigint;
    v_m     bigint;
    r       record;
BEGIN
    SELECT * INTO v_cfg FROM bcas_retention.managed_table WHERE app_schema = p_schema AND table_name = p_table;
    v_rel := to_regclass(format('%I.%I', p_schema, p_table));
    IF v_rel IS NULL OR NOT EXISTS (SELECT 1 FROM pg_partitioned_table WHERE partrelid = v_rel) THEN
        step := 'skipped'; detail := p_table || ' is not partitioned'; RETURN NEXT; RETURN;
    END IF;
    IF v_cfg.original_keys IS NULL THEN
        RAISE EXCEPTION 'no saved definitions for %.% in bcas_retention.managed_table', p_schema, p_table;
    END IF;

    EXECUTE format('LOCK TABLE %s IN ACCESS EXCLUSIVE MODE', v_rel);
    SELECT pg_get_userbyid(relowner) INTO v_owner FROM pg_class WHERE oid = v_rel;

    EXECUTE format('CREATE TABLE %I.%I (LIKE %s INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING STORAGE INCLUDING COMMENTS)',
                   p_schema, v_tmp, v_rel);
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, v_tmp, v_owner);
    PERFORM bcas_retention.copy_grants(v_rel, format('%I.%I', p_schema, v_tmp)::regclass);
    v_cols := bcas_retention.copy_columns(v_rel);
    EXECUTE format('INSERT INTO %I.%I (%s) SELECT %s FROM %s', p_schema, v_tmp, v_cols, v_cols, v_rel);
    GET DIAGNOSTICS v_n = ROW_COUNT;
    EXECUTE format('SELECT count(*) FROM %s', v_rel) INTO v_m;
    IF v_n <> v_m THEN
        RAISE EXCEPTION 'row count mismatch: % / %', v_m, v_n;
    END IF;
    step := 'copied'; detail := format('%s rows', v_n); RETURN NEXT;

    -- Keep the sequence: it is owned by the partitioned column and would be dropped with it.
    v_seq := pg_get_serial_sequence(v_rel::text, 'sync_id');
    IF v_seq IS NOT NULL THEN
        EXECUTE format('ALTER SEQUENCE %s OWNED BY %I.%I.sync_id', v_seq, p_schema, v_tmp);
    END IF;

    EXECUTE format('DROP TABLE %s', v_rel);
    EXECUTE format('ALTER TABLE %I.%I RENAME TO %I', p_schema, v_tmp, p_table);
    step := 'replaced'; detail := format('%s is a normal table again', p_table); RETURN NEXT;

    FOR r IN SELECT * FROM jsonb_to_recordset(v_cfg.original_keys -> 'keys') AS x(name text, type text, def text)
             ORDER BY CASE type WHEN 'p' THEN 1 WHEN 'u' THEN 2 ELSE 3 END LOOP
        EXECUTE format('ALTER TABLE %I.%I ADD CONSTRAINT %I %s', p_schema, p_table, r.name, r.def);
        step := 'constraint'; detail := format('%s %s', r.name, r.def); RETURN NEXT;
    END LOOP;
    EXECUTE format('CREATE INDEX IF NOT EXISTS %I ON %I.%I (payload_id)', p_table || '_payload_id_idx', p_schema, p_table);

    UPDATE bcas_retention.managed_table SET converted_at = NULL, updated_at = now()
    WHERE app_schema = p_schema AND table_name = p_table;
    PERFORM bcas_retention.log_action(p_table, 'reverted', p_table, v_n, NULL);
END $$;
