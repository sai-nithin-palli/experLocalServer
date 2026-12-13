-- =============================================================================
-- BCAS PARTITION FUNCTIONS
--
-- Installed into schema bcas_partition_mgmt by partition_setup.sh. Safe to run again.
--
-- Layout created for every managed table <t> (is_synced / received_at are configurable):
--
--   <t>                                 PARTITION BY LIST (is_synced)
--   |-- <t>_unsynced                    is_synced = false  -> never detached or dropped
--   `-- <t>_synced                      is_synced = true, PARTITION BY RANGE (received_at)
--       |-- <t>_synced_20261101         one partition per day
--       |-- <t>_synced_20261102
--       `-- <t>_synced_default          synced rows whose day has no partition
--
-- Life of a synced day:  created -> attached (in use) -> detached into the archive schema
--                        -> (optional export) -> dropped.
--
-- All functions run with search_path = pg_catalog, so every name they build is
-- schema-qualified and the saved definitions stay valid whatever search_path the caller uses.
-- =============================================================================

CREATE SCHEMA IF NOT EXISTS bcas_partition_mgmt;

-- One row per converted table. The original definitions are kept for the rollback.
CREATE TABLE IF NOT EXISTS bcas_partition_mgmt.managed_table (
    schema_name          text        NOT NULL,
    table_name           text        NOT NULL,
    sync_column          text        NOT NULL,
    date_column          text        NOT NULL,
    original_constraints jsonb       NOT NULL,
    original_indexes     jsonb       NOT NULL,
    original_sequences   jsonb       NOT NULL,
    converted_at         timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (schema_name, table_name)
);

-- Every create / detach / drop / move is written here (audit trail).
CREATE TABLE IF NOT EXISTS bcas_partition_mgmt.action_log (
    log_id        bigserial   PRIMARY KEY,
    logged_at     timestamptz NOT NULL DEFAULT now(),
    schema_name   text        NOT NULL,
    table_name    text        NOT NULL,
    action        text        NOT NULL,
    object_name   text,
    rows_affected bigint,
    detail        text
);
CREATE INDEX IF NOT EXISTS idx_action_log_table_time
    ON bcas_partition_mgmt.action_log (schema_name, table_name, logged_at);


-- -----------------------------------------------------------------------------
-- Small helpers
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.log_action(
    p_schema text, p_table text, p_action text, p_object text, p_rows bigint, p_detail text DEFAULT NULL)
RETURNS void LANGUAGE sql
SET search_path = pg_catalog AS $$
    INSERT INTO bcas_partition_mgmt.action_log (schema_name, table_name, action, object_name, rows_affected, detail)
    VALUES (p_schema, p_table, p_action, p_object, p_rows, p_detail);
$$;

-- Comma-separated, quoted list of the columns that can be copied (no dropped / generated columns).
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.copy_columns(p_rel regclass)
RETURNS text LANGUAGE sql STABLE
SET search_path = pg_catalog AS $$
    SELECT string_agg(quote_ident(attname), ', ' ORDER BY attnum)
    FROM pg_attribute
    WHERE attrelid = p_rel AND attnum > 0 AND NOT attisdropped AND attgenerated = '';
$$;

CREATE OR REPLACE FUNCTION bcas_partition_mgmt.check_identifier(p_name text)
RETURNS void LANGUAGE plpgsql IMMUTABLE
SET search_path = pg_catalog AS $$
BEGIN
    IF p_name IS NULL OR p_name !~ '^[a-z_][a-z0-9_]*$' THEN
        RAISE EXCEPTION 'invalid name "%": use lower-case letters, digits and _ only', p_name;
    END IF;
END $$;

CREATE OR REPLACE FUNCTION bcas_partition_mgmt.day_partition_name(p_table text, p_day date)
RETURNS text LANGUAGE sql IMMUTABLE
SET search_path = pg_catalog AS $$
    SELECT p_table || '_synced_' || to_char(p_day, 'YYYYMMDD');
$$;

-- Copies the table privileges of one relation to another (owner is handled separately).
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.copy_grants(p_from regclass, p_to regclass)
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
-- create_day: creates the synced partition of one day.
-- Returns -1 if the day already exists, otherwise the number of rows moved into it
-- from the default partition (PostgreSQL refuses to create a day while the default
-- partition holds rows of that day, so those rows are parked and put back).
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.create_day(p_schema text, p_table text, p_day date)
RETURNS bigint LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_date_col text;
    v_parent   text := p_table || '_synced';
    v_default  text := p_table || '_synced_default';
    v_part     text := bcas_partition_mgmt.day_partition_name(p_table, p_day);
    v_owner    text;
    v_cols     text;
    v_moved    bigint;
BEGIN
    SELECT date_column INTO v_date_col FROM bcas_partition_mgmt.managed_table
    WHERE schema_name = p_schema AND table_name = p_table;
    IF v_date_col IS NULL THEN
        RAISE EXCEPTION '%.% is not partitioned yet - run partition_setup.sh first', p_schema, p_table;
    END IF;

    IF to_regclass(format('%I.%I', p_schema, v_part)) IS NOT NULL THEN
        RETURN -1;
    END IF;

    SELECT pg_get_userbyid(relowner) INTO v_owner FROM pg_class
    WHERE oid = format('%I.%I', p_schema, p_table)::regclass;
    v_cols := bcas_partition_mgmt.copy_columns(format('%I.%I', p_schema, v_default)::regclass);

    DROP TABLE IF EXISTS pg_temp.bcas_parked;
    EXECUTE format('CREATE TEMP TABLE bcas_parked AS SELECT %s FROM %I.%I WITH NO DATA', v_cols, p_schema, v_default);
    EXECUTE format('WITH moved AS (DELETE FROM %I.%I WHERE %I >= %L AND %I < %L RETURNING %s)
                    INSERT INTO pg_temp.bcas_parked SELECT * FROM moved',
                   p_schema, v_default, v_date_col, p_day, v_date_col, p_day + 1, v_cols);
    GET DIAGNOSTICS v_moved = ROW_COUNT;

    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %I.%I FOR VALUES FROM (%L) TO (%L)',
                   p_schema, v_part, p_schema, v_parent, p_day, p_day + 1);
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, v_part, v_owner);

    IF v_moved > 0 THEN
        EXECUTE format('INSERT INTO %I.%I (%s) SELECT * FROM pg_temp.bcas_parked', p_schema, v_part, v_cols);
    END IF;
    DROP TABLE pg_temp.bcas_parked;

    PERFORM bcas_partition_mgmt.log_action(p_schema, p_table, 'created', v_part, v_moved,
        CASE WHEN v_moved > 0 THEN 'rows moved in from the default partition' END);
    RETURN v_moved;
END $$;


-- -----------------------------------------------------------------------------
-- convert_table: turns a normal table into the is_synced / day layout.
-- Runs in one transaction: if anything fails, the table is left exactly as it was.
-- The original table is kept as <t>_old.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.convert_table(
    p_schema     text,
    p_table      text,
    p_sync_col   text,
    p_date_col   text,
    p_days_ahead int,
    p_today      date DEFAULT current_date)
RETURNS TABLE (step text, detail text)
LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_rel       regclass;
    v_new       regclass;
    v_old       text := p_table || '_old';
    v_qold      text;
    v_owner     text;
    v_cols      text;
    v_cons      jsonb;
    v_idx       jsonb;
    v_seqs      jsonb;
    v_problem   text;
    v_n_old     bigint;
    v_n_new     bigint;
    v_next      bigint;
    v_seq_name  text;
    v_keycols   text;
    v_days      int := 0;
    r           record;
BEGIN
    PERFORM bcas_partition_mgmt.check_identifier(p_schema);
    PERFORM bcas_partition_mgmt.check_identifier(p_table);
    PERFORM bcas_partition_mgmt.check_identifier(p_sync_col);
    PERFORM bcas_partition_mgmt.check_identifier(p_date_col);

    v_rel := to_regclass(format('%I.%I', p_schema, p_table));
    IF v_rel IS NULL THEN
        RAISE EXCEPTION 'table %.% does not exist', p_schema, p_table;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_partitioned_table WHERE partrelid = v_rel) THEN
        step := 'skipped'; detail := 'already partitioned';
        RETURN NEXT; RETURN;
    END IF;
    IF length(p_table) > 47 THEN
        RAISE EXCEPTION 'table name % is longer than 47 characters; partition names would exceed 63', p_table;
    END IF;
    IF to_regclass(format('%I.%I', p_schema, v_old)) IS NOT NULL THEN
        RAISE EXCEPTION '%.% already exists (left from an earlier run) - drop or rename it first', p_schema, v_old;
    END IF;

    -- ---- Checks: anything that cannot be moved safely stops the conversion ----
    IF NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = v_rel AND attname = p_sync_col
                   AND NOT attisdropped AND atttypid = 'boolean'::regtype) THEN
        RAISE EXCEPTION 'column %.% must exist and be boolean', p_table, p_sync_col;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = v_rel AND attname = p_date_col AND NOT attisdropped
                   AND atttypid IN ('timestamp'::regtype, 'timestamptz'::regtype, 'date'::regtype)) THEN
        RAISE EXCEPTION 'column %.% must exist and be timestamp, timestamptz or date', p_table, p_date_col;
    END IF;
    EXECUTE format('SELECT count(*) FROM %s WHERE %I IS NULL OR %I IS NULL', v_rel, p_sync_col, p_date_col)
        INTO v_n_old;
    IF v_n_old > 0 THEN
        RAISE EXCEPTION '% rows of % have NULL in % or % - fix them first', v_n_old, p_table, p_sync_col, p_date_col;
    END IF;

    SELECT string_agg(format('%s.%s', conrelid::regclass, conname), ', ') INTO v_problem
    FROM pg_constraint WHERE confrelid = v_rel AND contype = 'f';
    IF v_problem IS NOT NULL THEN
        RAISE EXCEPTION 'other tables have foreign keys to %: %. A foreign key cannot point to this layout.',
            p_table, v_problem;
    END IF;

    SELECT string_agg(DISTINCT rw.ev_class::regclass::text, ', ') INTO v_problem
    FROM pg_depend d JOIN pg_rewrite rw ON rw.oid = d.objid
    WHERE d.classid = 'pg_rewrite'::regclass AND d.refobjid = v_rel AND rw.ev_class <> v_rel;
    IF v_problem IS NOT NULL THEN
        RAISE EXCEPTION 'views use %: %. Drop them first and re-create them after the conversion.', p_table, v_problem;
    END IF;

    SELECT string_agg(tgname, ', ') INTO v_problem FROM pg_trigger WHERE tgrelid = v_rel AND NOT tgisinternal;
    IF v_problem IS NOT NULL THEN
        RAISE EXCEPTION 'triggers on %: %. Drop them first and re-create them after the conversion.', p_table, v_problem;
    END IF;

    IF EXISTS (SELECT 1 FROM pg_inherits WHERE inhrelid = v_rel OR inhparent = v_rel) THEN
        RAISE EXCEPTION '% uses table inheritance - not supported', p_table;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = v_rel AND contype = 'x') THEN
        RAISE EXCEPTION '% has an exclusion constraint - not supported', p_table;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_index i WHERE i.indrelid = v_rel AND i.indisunique
               AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid)) THEN
        RAISE EXCEPTION '% has a UNIQUE INDEX that is not a constraint - turn it into a UNIQUE constraint first', p_table;
    END IF;

    -- ---- Save the original definitions (used to build the new table and for the rollback) ----
    SELECT pg_get_userbyid(relowner) INTO v_owner FROM pg_class WHERE oid = v_rel;

    SELECT COALESCE(jsonb_agg(jsonb_build_object(
               'name', c.conname, 'type', c.contype, 'def', pg_get_constraintdef(c.oid),
               'columns', (SELECT jsonb_agg(a.attname ORDER BY k.ord)
                           FROM unnest(c.conkey) WITH ORDINALITY k(attnum, ord)
                           JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum))
           ORDER BY c.contype, c.conname), '[]')
    INTO v_cons
    FROM pg_constraint c WHERE c.conrelid = v_rel AND c.contype IN ('p', 'u', 'f');

    SELECT COALESCE(jsonb_agg(jsonb_build_object('name', ic.relname, 'def', pg_get_indexdef(i.indexrelid))
           ORDER BY ic.relname), '[]')
    INTO v_idx
    FROM pg_index i JOIN pg_class ic ON ic.oid = i.indexrelid
    WHERE i.indrelid = v_rel
      AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid);

    SELECT COALESCE(jsonb_agg(jsonb_build_object(
               'column', a.attname, 'identity', a.attidentity,
               'sequence', pg_get_serial_sequence(v_rel::text, a.attname))), '[]')
    INTO v_seqs
    FROM pg_attribute a
    WHERE a.attrelid = v_rel AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_get_serial_sequence(v_rel::text, a.attname) IS NOT NULL;

    EXECUTE format('LOCK TABLE %s IN ACCESS EXCLUSIVE MODE', v_rel);

    -- ---- 1. Keep the old table as <t>_old and free the index names ----
    EXECUTE format('ALTER TABLE %s RENAME TO %I', v_rel, v_old);
    v_qold := format('%I.%I', p_schema, v_old);
    FOR r IN SELECT conname FROM pg_constraint WHERE conrelid = v_rel AND contype IN ('p', 'u') LOOP
        EXECUTE format('ALTER TABLE %s RENAME CONSTRAINT %I TO %I', v_qold, r.conname, left(r.conname, 59) || '_old');
    END LOOP;
    FOR r IN SELECT ic.relname FROM pg_index i JOIN pg_class ic ON ic.oid = i.indexrelid
             WHERE i.indrelid = v_rel AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid) LOOP
        EXECUTE format('ALTER INDEX %I.%I RENAME TO %I', p_schema, r.relname, left(r.relname, 59) || '_old');
    END LOOP;
    step := 'renamed'; detail := format('%s.%s -> %s', p_schema, p_table, v_old); RETURN NEXT;

    -- ---- 2. New table: same columns, defaults, NOT NULL and CHECK constraints ----
    EXECUTE format('CREATE TABLE %I.%I (LIKE %s INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING STORAGE
                    INCLUDING COMMENTS INCLUDING GENERATED) PARTITION BY LIST (%I)',
                   p_schema, p_table, v_qold, p_sync_col);
    v_new := format('%I.%I', p_schema, p_table)::regclass;
    EXECUTE format('ALTER TABLE %s OWNER TO %I', v_new, v_owner);
    PERFORM bcas_partition_mgmt.copy_grants(v_qold::regclass, v_new);

    -- Identity columns become a normal sequence default (PostgreSQL 16 has no identity on
    -- partitioned tables). Numbering continues after the old values. Serial sequences move over.
    FOR r IN SELECT * FROM jsonb_to_recordset(v_seqs) AS x("column" text, identity text, sequence text) LOOP
        IF r.identity IN ('a', 'd') THEN
            EXECUTE format('SELECT GREATEST(COALESCE(max(%I), 0), (SELECT last_value FROM %s)) + 1 FROM %s',
                           r."column", r.sequence, v_qold) INTO v_next;
            v_seq_name := left(p_table || '_' || r."column", 58) || '_pseq';
            EXECUTE format('CREATE SEQUENCE %I.%I', p_schema, v_seq_name);
            EXECUTE format('ALTER SEQUENCE %I.%I OWNER TO %I', p_schema, v_seq_name, v_owner);
            PERFORM setval(format('%I.%I', p_schema, v_seq_name), v_next, false);
            EXECUTE format('ALTER TABLE %s ALTER COLUMN %I SET DEFAULT nextval(%L)',
                           v_new, r."column", format('%I.%I', p_schema, v_seq_name));
            EXECUTE format('ALTER SEQUENCE %I.%I OWNED BY %s.%I', p_schema, v_seq_name, v_new, r."column");
            -- Whoever may insert into the table must be able to use the sequence.
            FOR v_problem IN
                SELECT DISTINCT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE quote_ident(pg_get_userbyid(a.grantee)) END
                FROM pg_class c, aclexplode(c.relacl) a
                WHERE c.oid = v_new AND a.privilege_type = 'INSERT' AND a.grantee <> c.relowner
            LOOP
                EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %I.%I TO %s', p_schema, v_seq_name, v_problem);
            END LOOP;
            step := 'sequence'; detail := format('%s now uses %s, next value %s', r."column", v_seq_name, v_next);
        ELSE
            EXECUTE format('ALTER SEQUENCE %s OWNED BY %s.%I', r.sequence, v_new, r."column");
            step := 'sequence'; detail := format('%s keeps %s', r."column", r.sequence);
        END IF;
        RETURN NEXT;
    END LOOP;

    -- ---- 3. Keys: PRIMARY KEY / UNIQUE must contain the partition columns ----
    FOR r IN SELECT * FROM jsonb_to_recordset(v_cons) AS x(name text, type text, def text, columns jsonb) LOOP
        IF r.type IN ('p', 'u') THEN
            SELECT string_agg(quote_ident(c), ', ') INTO v_keycols
            FROM (SELECT jsonb_array_elements_text(r.columns) AS c
                  UNION ALL SELECT p_sync_col WHERE NOT r.columns ? p_sync_col
                  UNION ALL SELECT p_date_col WHERE NOT r.columns ? p_date_col) k;
            EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I %s (%s)', v_new, r.name,
                           CASE r.type WHEN 'p' THEN 'PRIMARY KEY' ELSE 'UNIQUE' END, v_keycols);
            step := 'key'; detail := format('%s (%s)', r.name, v_keycols);
        ELSE
            EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I %s', v_new, r.name, r.def);
            step := 'foreign key'; detail := format('%s %s', r.name, r.def);
        END IF;
        RETURN NEXT;
    END LOOP;

    FOR r IN SELECT * FROM jsonb_to_recordset(v_idx) AS x(name text, def text) LOOP
        EXECUTE r.def;
        step := 'index'; detail := r.name; RETURN NEXT;
    END LOOP;

    -- ---- 4. Partitions ----
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %s FOR VALUES IN (false)', p_schema, p_table || '_unsynced', v_new);
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %s FOR VALUES IN (true) PARTITION BY RANGE (%I)',
                   p_schema, p_table || '_synced', v_new, p_date_col);
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %I.%I DEFAULT',
                   p_schema, p_table || '_synced_default', p_schema, p_table || '_synced');
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, p_table || '_unsynced', v_owner);
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, p_table || '_synced', v_owner);
    EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_schema, p_table || '_synced_default', v_owner);

    INSERT INTO bcas_partition_mgmt.managed_table
        (schema_name, table_name, sync_column, date_column, original_constraints, original_indexes, original_sequences)
    VALUES (p_schema, p_table, p_sync_col, p_date_col, v_cons, v_idx, v_seqs);

    -- One day partition for every day that has synced rows, plus today and the days ahead.
    FOR r IN EXECUTE format(
        'SELECT DISTINCT (%I)::date AS day FROM %s WHERE %I
         UNION SELECT generate_series(%L::date, %L::date, interval ''1 day'')::date ORDER BY 1',
        p_date_col, v_qold, p_sync_col, p_today, p_today + p_days_ahead)
    LOOP
        PERFORM bcas_partition_mgmt.create_day(p_schema, p_table, r.day);
        v_days := v_days + 1;
    END LOOP;
    step := 'partitions'; detail := format('%s_unsynced, %s_synced with %s day partitions + default',
                                           p_table, p_table, v_days);
    RETURN NEXT;

    -- ---- 5. Copy the rows; every row lands in its own partition ----
    v_cols := bcas_partition_mgmt.copy_columns(v_qold::regclass);
    EXECUTE format('INSERT INTO %s (%s) SELECT %s FROM %s', v_new, v_cols, v_cols, v_qold);
    GET DIAGNOSTICS v_n_new = ROW_COUNT;
    EXECUTE format('SELECT count(*) FROM %s', v_qold) INTO v_n_old;
    IF v_n_new <> v_n_old THEN
        RAISE EXCEPTION 'row count mismatch: old % / new % - nothing was changed', v_n_old, v_n_new;
    END IF;

    PERFORM bcas_partition_mgmt.log_action(p_schema, p_table, 'converted', p_table, v_n_new,
        format('old table kept as %s', v_old));
    step := 'copied'; detail := format('%s rows (old table %s rows)', v_n_new, v_n_old);
    RETURN NEXT;
END $$;


-- -----------------------------------------------------------------------------
-- maintain: one maintenance run for one table (called by partition_maintenance.sh).
--   1. creates today and the next p_days_ahead days
--   2. gives a partition to rows that fell into the default partition and are still inside the retention
--   3. DETACHES synced days older than the retention and moves them to the archive schema
--   4. moves late rows (synced after their day was already detached) from the default into the archive
-- The DROP of archived days is a separate step (drop_archived) so that the shell script can
-- export a day before it is dropped.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.maintain(
    p_schema         text,
    p_table          text,
    p_retention_days int,
    p_days_ahead     int,
    p_archive_schema text,
    p_today          date DEFAULT current_date)
RETURNS TABLE (step text, object_name text, rows_affected bigint)
LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_date_col text;
    v_parent   text := p_table || '_synced';
    v_default  text := p_table || '_synced_default';
    v_day_re   text := '^' || p_table || '_synced_[0-9]{8}$';
    v_cutoff   date := p_today - p_retention_days;
    v_owner    text;
    v_cols     text;
    v_part     text;
    v_day      date;
    v_rows     bigint;
BEGIN
    PERFORM bcas_partition_mgmt.check_identifier(p_schema);
    PERFORM bcas_partition_mgmt.check_identifier(p_table);
    PERFORM bcas_partition_mgmt.check_identifier(p_archive_schema);
    IF p_retention_days < 1 OR p_days_ahead < 0 THEN
        RAISE EXCEPTION 'retention_days must be >= 1 and days_ahead >= 0';
    END IF;
    SELECT date_column INTO v_date_col FROM bcas_partition_mgmt.managed_table
    WHERE schema_name = p_schema AND table_name = p_table;
    IF v_date_col IS NULL THEN
        RAISE EXCEPTION '%.% is not partitioned yet - run partition_setup.sh first', p_schema, p_table;
    END IF;

    SELECT pg_get_userbyid(relowner) INTO v_owner FROM pg_class
    WHERE oid = format('%I.%I', p_schema, p_table)::regclass;
    v_cols := bcas_partition_mgmt.copy_columns(format('%I.%I', p_schema, v_default)::regclass);
    EXECUTE format('CREATE SCHEMA IF NOT EXISTS %I', p_archive_schema);

    -- 1. Today and the days ahead.
    FOR v_day IN SELECT generate_series(p_today, p_today + p_days_ahead, interval '1 day')::date LOOP
        v_rows := bcas_partition_mgmt.create_day(p_schema, p_table, v_day);
        IF v_rows >= 0 THEN
            step := 'created'; object_name := bcas_partition_mgmt.day_partition_name(p_table, v_day);
            rows_affected := v_rows; RETURN NEXT;
        END IF;
    END LOOP;

    -- 2. Rows in the default partition whose day is inside the retention but has no partition
    --    (job did not run for some days, or the retention was increased). Future days are left
    --    in the default until their day is created in step 1 of a later run.
    FOR v_day IN EXECUTE format('SELECT DISTINCT (%I)::date FROM %I.%I WHERE %I >= %L AND %I < %L ORDER BY 1',
                                v_date_col, p_schema, v_default, v_date_col, v_cutoff,
                                v_date_col, p_today + p_days_ahead + 1) LOOP
        v_rows := bcas_partition_mgmt.create_day(p_schema, p_table, v_day);
        IF v_rows >= 0 THEN
            step := 'created from default'; object_name := bcas_partition_mgmt.day_partition_name(p_table, v_day);
            rows_affected := v_rows; RETURN NEXT;
        END IF;
    END LOOP;

    -- 3. Detach synced days older than the retention and move them to the archive schema.
    --    They hold only synced rows, so no unsent data can be lost. <t>_unsynced is never touched.
    FOR v_part, v_day IN
        SELECT c.relname, to_date(right(c.relname, 8), 'YYYYMMDD')
        FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
        WHERE i.inhparent = format('%I.%I', p_schema, v_parent)::regclass AND c.relname ~ v_day_re
        ORDER BY 2
    LOOP
        CONTINUE WHEN v_day >= v_cutoff;
        EXECUTE format('SELECT count(*) FROM %I.%I', p_schema, v_part) INTO v_rows;
        EXECUTE format('ALTER TABLE %I.%I DETACH PARTITION %I.%I', p_schema, v_parent, p_schema, v_part);
        IF to_regclass(format('%I.%I', p_archive_schema, v_part)) IS NULL THEN
            EXECUTE format('ALTER TABLE %I.%I SET SCHEMA %I', p_schema, v_part, p_archive_schema);
        ELSE
            -- The archive already has this day (late rows moved earlier): merge into it.
            EXECUTE format('INSERT INTO %I.%I (%s) SELECT %s FROM %I.%I',
                           p_archive_schema, v_part, v_cols, v_cols, p_schema, v_part);
            EXECUTE format('DROP TABLE %I.%I', p_schema, v_part);
        END IF;
        PERFORM bcas_partition_mgmt.log_action(p_schema, p_table, 'detached', v_part, v_rows,
            format('moved to schema %s', p_archive_schema));
        step := 'detached'; object_name := p_archive_schema || '.' || v_part; rows_affected := v_rows;
        RETURN NEXT;
    END LOOP;

    -- 4. Late rows: synced after their day was already detached, so they landed in the default.
    FOR v_day IN EXECUTE format('SELECT DISTINCT (%I)::date FROM %I.%I WHERE %I < %L ORDER BY 1',
                                v_date_col, p_schema, v_default, v_date_col, v_cutoff) LOOP
        v_part := bcas_partition_mgmt.day_partition_name(p_table, v_day);
        IF to_regclass(format('%I.%I', p_archive_schema, v_part)) IS NULL THEN
            EXECUTE format('CREATE TABLE %I.%I (LIKE %I.%I INCLUDING DEFAULTS)',
                           p_archive_schema, v_part, p_schema, v_default);
            EXECUTE format('ALTER TABLE %I.%I OWNER TO %I', p_archive_schema, v_part, v_owner);
        END IF;
        EXECUTE format('WITH moved AS (DELETE FROM %I.%I WHERE %I >= %L AND %I < %L RETURNING %s)
                        INSERT INTO %I.%I (%s) SELECT * FROM moved',
                       p_schema, v_default, v_date_col, v_day, v_date_col, v_day + 1, v_cols,
                       p_archive_schema, v_part, v_cols);
        GET DIAGNOSTICS v_rows = ROW_COUNT;
        PERFORM bcas_partition_mgmt.log_action(p_schema, p_table, 'late rows archived', v_part, v_rows,
            'synced after the day was detached');
        step := 'late rows archived'; object_name := p_archive_schema || '.' || v_part; rows_affected := v_rows;
        RETURN NEXT;
    END LOOP;
END $$;


-- -----------------------------------------------------------------------------
-- archived_days: archived (detached) days of one table older than p_before.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.archived_days(p_archive_schema text, p_table text, p_before date)
RETURNS TABLE (table_name text, day date)
LANGUAGE sql STABLE
SET search_path = pg_catalog AS $$
    SELECT c.relname::text, to_date(right(c.relname, 8), 'YYYYMMDD')
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = p_archive_schema AND c.relkind = 'r'
      AND c.relname ~ ('^' || p_table || '_synced_[0-9]{8}$')
      AND to_date(right(c.relname, 8), 'YYYYMMDD') < p_before
    ORDER BY 2;
$$;


-- -----------------------------------------------------------------------------
-- drop_archived: drops one archived day. Returns the number of rows it held.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.drop_archived(
    p_archive_schema text, p_schema text, p_table text, p_day_table text)
RETURNS bigint LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    v_rows bigint;
BEGIN
    PERFORM bcas_partition_mgmt.check_identifier(p_day_table);
    IF p_day_table !~ ('^' || p_table || '_synced_[0-9]{8}$') THEN
        RAISE EXCEPTION '% is not a day partition of %', p_day_table, p_table;
    END IF;
    IF to_regclass(format('%I.%I', p_archive_schema, p_day_table)) IS NULL THEN
        RETURN 0;
    END IF;
    EXECUTE format('SELECT count(*) FROM %I.%I', p_archive_schema, p_day_table) INTO v_rows;
    EXECUTE format('DROP TABLE %I.%I', p_archive_schema, p_day_table);
    PERFORM bcas_partition_mgmt.log_action(p_schema, p_table, 'dropped', p_archive_schema || '.' || p_day_table, v_rows);
    RETURN v_rows;
END $$;


-- -----------------------------------------------------------------------------
-- revert_table: rollback. Builds a normal table again with the original keys, indexes and
-- identity column, copies every attached row back, and drops the partitioned table.
-- Days already detached into the archive schema are NOT copied back.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION bcas_partition_mgmt.revert_table(p_schema text, p_table text)
RETURNS TABLE (step text, detail text)
LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE
    m         bcas_partition_mgmt.managed_table;
    v_part    regclass;
    v_tmp     text := left(p_table, 51) || '_partitioned';
    v_qtmp    text;
    v_new     regclass;
    v_owner   text;
    v_cols    text;
    v_n_old   bigint;
    v_n_new   bigint;
    v_next    bigint;
    r         record;
BEGIN
    SELECT * INTO m FROM bcas_partition_mgmt.managed_table WHERE schema_name = p_schema AND table_name = p_table;
    IF NOT FOUND THEN
        RAISE EXCEPTION '%.% is not managed by these scripts', p_schema, p_table;
    END IF;
    v_part := format('%I.%I', p_schema, p_table)::regclass;
    IF to_regclass(format('%I.%I', p_schema, v_tmp)) IS NOT NULL THEN
        RAISE EXCEPTION '%.% already exists - drop it first', p_schema, v_tmp;
    END IF;
    SELECT pg_get_userbyid(relowner) INTO v_owner FROM pg_class WHERE oid = v_part;

    EXECUTE format('LOCK TABLE %s IN ACCESS EXCLUSIVE MODE', v_part);

    -- Free the original names used on the partitioned parent.
    EXECUTE format('ALTER TABLE %s RENAME TO %I', v_part, v_tmp);
    v_qtmp := format('%I.%I', p_schema, v_tmp);
    FOR r IN SELECT conname FROM pg_constraint WHERE conrelid = v_part AND contype IN ('p', 'u') LOOP
        EXECUTE format('ALTER TABLE %s RENAME CONSTRAINT %I TO %I', v_qtmp, r.conname, left(r.conname, 58) || '_part');
    END LOOP;
    FOR r IN SELECT ic.relname FROM pg_index i JOIN pg_class ic ON ic.oid = i.indexrelid
             WHERE i.indrelid = v_part AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid) LOOP
        EXECUTE format('ALTER INDEX %I.%I RENAME TO %I', p_schema, r.relname, left(r.relname, 58) || '_part');
    END LOOP;

    EXECUTE format('CREATE TABLE %I.%I (LIKE %s INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING STORAGE
                    INCLUDING COMMENTS INCLUDING GENERATED)', p_schema, p_table, v_qtmp);
    v_new := format('%I.%I', p_schema, p_table)::regclass;
    EXECUTE format('ALTER TABLE %s OWNER TO %I', v_new, v_owner);
    PERFORM bcas_partition_mgmt.copy_grants(v_part, v_new);

    v_cols := bcas_partition_mgmt.copy_columns(v_part);
    EXECUTE format('INSERT INTO %s (%s) SELECT %s FROM %s', v_new, v_cols, v_cols, v_qtmp);
    GET DIAGNOSTICS v_n_new = ROW_COUNT;
    EXECUTE format('SELECT count(*) FROM %s', v_qtmp) INTO v_n_old;
    IF v_n_new <> v_n_old THEN
        RAISE EXCEPTION 'row count mismatch: partitioned % / new % - nothing was changed', v_n_old, v_n_new;
    END IF;
    step := 'copied'; detail := format('%s rows', v_n_new); RETURN NEXT;

    FOR r IN SELECT * FROM jsonb_to_recordset(m.original_constraints) AS x(name text, type text, def text) LOOP
        EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I %s', v_new, r.name, r.def);
        step := 'constraint'; detail := format('%s %s', r.name, r.def); RETURN NEXT;
    END LOOP;
    FOR r IN SELECT * FROM jsonb_to_recordset(m.original_indexes) AS x(name text, def text) LOOP
        EXECUTE r.def;
        step := 'index'; detail := r.name; RETURN NEXT;
    END LOOP;

    FOR r IN SELECT * FROM jsonb_to_recordset(m.original_sequences) AS x("column" text, identity text, sequence text) LOOP
        IF r.identity IN ('a', 'd') THEN
            EXECUTE format('SELECT COALESCE(max(%I), 0) + 1 FROM %s', r."column", v_new) INTO v_next;
            EXECUTE format('ALTER TABLE %s ALTER COLUMN %I DROP DEFAULT', v_new, r."column");
            EXECUTE format('ALTER TABLE %s ALTER COLUMN %I ADD GENERATED %s AS IDENTITY', v_new, r."column",
                           CASE r.identity WHEN 'a' THEN 'ALWAYS' ELSE 'BY DEFAULT' END);
            PERFORM setval(pg_get_serial_sequence(v_new::text, r."column"), v_next, false);
            step := 'identity'; detail := format('%s restored, next value %s', r."column", v_next);
        ELSE
            EXECUTE format('ALTER SEQUENCE %s OWNED BY %s.%I', r.sequence, v_new, r."column");
            step := 'sequence'; detail := format('%s keeps %s', r."column", r.sequence);
        END IF;
        RETURN NEXT;
    END LOOP;

    EXECUTE format('DROP TABLE %s CASCADE', v_qtmp);
    DELETE FROM bcas_partition_mgmt.managed_table WHERE schema_name = p_schema AND table_name = p_table;
    PERFORM bcas_partition_mgmt.log_action(p_schema, p_table, 'reverted', p_table, v_n_new,
        'back to a normal table; archived days were not copied back');
    step := 'reverted'; detail := 'partitioned table dropped, normal table in place'; RETURN NEXT;
END $$;
