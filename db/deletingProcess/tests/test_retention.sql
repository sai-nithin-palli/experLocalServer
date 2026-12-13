-- =============================================================================
-- End-to-end test of the deletion process on the Hibernate-like fixture.
-- Run by run_tests.sh in a throwaway database: psql -v app_schema=bcas_test -f test_retention.sql
-- Every check raises an exception on failure (ON_ERROR_STOP stops the run).
-- "Today" is pinned with bcas_retention.settings.today_override = 2026-11-03.
-- =============================================================================
\set ON_ERROR_STOP on
\set app_schema bcas_test
\set retention_days 15
\set future_days 3
SET client_min_messages = warning;

UPDATE bcas_retention.settings
SET today_override = '2026-11-03', time_zone = 'Asia/Kolkata', run_every_days = 1, last_cleanup_on = NULL;

INSERT INTO bcas_test.key_management (created_at, created_by, updated_at, updated_by, source, vendor_code, key_version, key_type, algorithm)
VALUES (now(), 't', now(), 't', 'CENTRAL', 'NA', 'v1', 'SECRET', 'AES');

-- ----- Test helpers ------------------------------------------------------------
CREATE TABLE bcas_test.t_map (prefix text PRIMARY KEY, inbox text, outbox text, payload text, entity_type text);
INSERT INTO bcas_test.t_map VALUES
    ('acc', 'sync_access_inbox_device',    'sync_access_outbox_central',    'sync_access_payload_store',    'ACCESS_LOG_SYNC'),
    ('hb',  'sync_heartbeat_inbox_device', 'sync_heartbeat_outbox_central', 'sync_heartbeat_payload_store', 'DEVICE_HEARTBEAT_SYNC'),
    ('dev', 'sync_inbox_device',           'sync_outbox_central',           'sync_payload_store',           'DEVICE_SECURITY_ALERT_SYNC'),
    ('cen', 'sync_inbox_central',          'sync_outbox_device',            'sync_payload_store',           'AEP_SYNC');
CREATE TABLE bcas_test.t_rows (prefix text, tag text, sync_id bigint, payload_id bigint, PRIMARY KEY (prefix, tag));

CREATE FUNCTION bcas_test.t_assert(p_ok boolean, p_msg text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF p_ok IS NOT TRUE THEN RAISE EXCEPTION 'TEST FAILED: %', p_msg; END IF;
    RAISE WARNING 'ok: %', p_msg;
END $$;

-- One inbox row + its payload + its outbox rows (a FAILED attempt, plus SYNCED if synced),
-- the way the schedulers write them. received_at = today - p_days at 12:00.
CREATE FUNCTION bcas_test.t_add(p_prefix text, p_tag text, p_days int, p_synced boolean) RETURNS bigint
LANGUAGE plpgsql AS $$
DECLARE
    m     bcas_test.t_map%ROWTYPE;
    v_at  timestamp := (bcas_retention.today() - p_days) + time '12:00';
    v_pay bigint;
    v_id  bigint;
BEGIN
    SELECT * INTO m FROM bcas_test.t_map WHERE prefix = p_prefix;
    EXECUTE format('INSERT INTO bcas_test.%I (created_at, created_by, updated_at, updated_by, storage_type, payload_data, stored_at, encryption_key_id)
                    VALUES (%L, ''t'', %L, ''t'', 1, ''{"enc":"x"}'', %L, 1) RETURNING payload_id', m.payload, v_at, v_at, v_at)
        INTO v_pay;
    EXECUTE format('INSERT INTO bcas_test.%I (created_at, created_by, updated_at, updated_by, entity_type, payload_id, sync_type,
                        processed, processing_status, received_at, is_synced, request_id)
                    VALUES (%L, ''t'', %L, ''t'', %L, %s, 1, %L, %s, %L, %L, %L) RETURNING sync_id',
                   m.inbox, v_at, v_at, m.entity_type, v_pay, p_synced, CASE WHEN p_synced THEN 3 ELSE 4 END,
                   v_at, p_synced, p_prefix || '-' || p_tag)
        INTO v_id;
    EXECUTE format('INSERT INTO bcas_test.%I (created_at, created_by, updated_at, updated_by, entity_type, entity_id, payload_id, sync_type, status, processed)
                    VALUES (%L, ''t'', %L, ''t'', %L, %s, %s, 1, 2, false)', m.outbox, v_at, v_at, m.entity_type, v_id, v_pay);
    IF p_synced THEN
        EXECUTE format('INSERT INTO bcas_test.%I (created_at, created_by, updated_at, updated_by, entity_type, entity_id, payload_id, sync_type, status, processed)
                        VALUES (%L, ''t'', %L, ''t'', %L, %s, %s, 1, 1, true)', m.outbox, v_at, v_at, m.entity_type, v_id, v_pay);
    END IF;
    INSERT INTO bcas_test.t_rows VALUES (p_prefix, p_tag, v_id, v_pay);
    RETURN v_id;
END $$;

-- Inbox / outbox / payload row counts of one tagged row.
CREATE FUNCTION bcas_test.t_counts(p_prefix text, p_tag text) RETURNS text LANGUAGE plpgsql AS $$
DECLARE
    m  bcas_test.t_map%ROWTYPE;
    r  bcas_test.t_rows%ROWTYPE;
    a bigint; b bigint; c bigint;
BEGIN
    SELECT * INTO m FROM bcas_test.t_map WHERE prefix = p_prefix;
    SELECT * INTO r FROM bcas_test.t_rows WHERE prefix = p_prefix AND tag = p_tag;
    EXECUTE format('SELECT count(*) FROM bcas_test.%I WHERE sync_id = %s', m.inbox, r.sync_id) INTO a;
    EXECUTE format('SELECT count(*) FROM bcas_test.%I WHERE entity_id = %s OR payload_id = %s', m.outbox, r.sync_id, r.payload_id) INTO b;
    EXECUTE format('SELECT count(*) FROM bcas_test.%I WHERE payload_id = %s', m.payload, r.payload_id) INTO c;
    RETURN format('%s/%s/%s', a, b, c);
END $$;

CREATE FUNCTION bcas_test.t_partition(p_prefix text, p_tag text) RETURNS text LANGUAGE plpgsql AS $$
DECLARE v text;
BEGIN
    EXECUTE format('SELECT tableoid::regclass::text FROM bcas_test.%I WHERE request_id = %L',
                   (SELECT inbox FROM bcas_test.t_map WHERE prefix = p_prefix), p_prefix || '-' || p_tag) INTO v;
    RETURN v;
END $$;

-- ----- Data: the same set for each of the 4 inboxes ------------------------------
SELECT bcas_test.t_add(p, '45-synced',    45, true),
       bcas_test.t_add(p, '20-synced',    20, true),
       bcas_test.t_add(p, '45-unsynced',  45, false),
       bcas_test.t_add(p, '14-synced',    14, true),
       bcas_test.t_add(p, '10-unsynced',  10, false),
       bcas_test.t_add(p, '10-synced',    10, true),
       bcas_test.t_add(p, '0-synced',      0, true),
       bcas_test.t_add(p, '0-unsynced',    0, false)
FROM unnest(ARRAY['acc', 'hb', 'dev', 'cen']) p;

-- An outbox row with its own payload and no inbox (old AEP path) - must never be touched.
INSERT INTO bcas_test.sync_payload_store (created_at, created_by, updated_at, updated_by, stored_at, encryption_key_id)
VALUES (now(), 't', now(), 't', now(), 1);
INSERT INTO bcas_test.sync_outbox_central (created_at, created_by, updated_at, updated_by, payload_id, sync_type, status, processed, error_message)
VALUES (now(), 't', now(), 't', currval('bcas_test.sync_payload_store_payload_id_seq'), 2, 0, false, 'orphan');

CREATE TEMP TABLE before_counts AS
SELECT 'acc' p, (SELECT count(*) FROM bcas_test.sync_access_inbox_device) n
UNION ALL SELECT 'hb',  (SELECT count(*) FROM bcas_test.sync_heartbeat_inbox_device)
UNION ALL SELECT 'dev', (SELECT count(*) FROM bcas_test.sync_inbox_device)
UNION ALL SELECT 'cen', (SELECT count(*) FROM bcas_test.sync_inbox_central);
SELECT max(sync_id) AS max_acc_id FROM bcas_test.sync_access_inbox_device \gset

-- ----- 1. Conversion -------------------------------------------------------------
\echo '== 1. conversion'
\ir ../02_convert_inbox_tables.sql
SET client_min_messages = warning;

SELECT bcas_test.t_assert(count(*) = 4, 'all 4 inboxes are partitioned')
FROM pg_partitioned_table WHERE partrelid::regclass::text IN
    ('bcas_test.sync_access_inbox_device', 'bcas_test.sync_heartbeat_inbox_device', 'bcas_test.sync_inbox_device', 'bcas_test.sync_inbox_central');
SELECT bcas_test.t_assert(n = (SELECT count(*) FROM bcas_test.sync_access_inbox_device), 'acc row count unchanged') FROM before_counts WHERE p = 'acc';
SELECT bcas_test.t_assert(n = (SELECT count(*) FROM bcas_test.sync_inbox_central), 'cen row count unchanged') FROM before_counts WHERE p = 'cen';
SELECT bcas_test.t_assert(bcas_test.t_partition('acc', '45-synced') = 'bcas_test.sync_access_inbox_device_synced_20260919', 'old synced row is in its day partition');
SELECT bcas_test.t_assert(bcas_test.t_partition('acc', '45-unsynced') = 'bcas_test.sync_access_inbox_device_unsynced', 'unsynced row is in the unsynced partition');
SELECT bcas_test.t_assert(to_regclass('bcas_test.sync_inbox_central_synced_20261106') IS NOT NULL, 'future day partitions exist (today + 3)');
SELECT bcas_test.t_assert(count(*) = 0, 'old tables have no foreign keys left')
FROM pg_constraint WHERE contype = 'f' AND conrelid::regclass::text LIKE 'bcas_test.%\_old';
SELECT bcas_test.t_assert(count(*) = 4, 'payload FK moved to the partitioned parents')
FROM pg_constraint c JOIN pg_class r ON r.oid = c.conrelid
WHERE c.contype = 'f' AND r.relkind = 'p' AND NOT r.relispartition AND r.relnamespace = 'bcas_test'::regnamespace;

-- New rows (Hibernate inserts without sync_id) continue the old numbering.
SELECT bcas_test.t_add('acc', 'new-after-convert', 0, false) AS new_id \gset
SELECT bcas_test.t_assert(:new_id > :max_acc_id, 'sync_id sequence continues after the old values');

-- Same request again while the first is not synced: blocked by the unsynced unique index.
DO $$
BEGIN
    INSERT INTO bcas_test.sync_access_inbox_device (created_at, created_by, updated_at, updated_by, entity_type, sync_type, processed, received_at, is_synced, request_id)
    VALUES (now(), 't', now(), 't', 'ACCESS_LOG_SYNC', 1, false, now(), false, 'acc-0-unsynced');
    RAISE EXCEPTION 'TEST FAILED: duplicate request was accepted';
EXCEPTION WHEN unique_violation THEN
    RAISE WARNING 'ok: duplicate unsynced request rejected';
END $$;

-- ----- 2. Sync moves the row (what markXxxInboxProcessed does) --------------------
\echo '== 2. row moves when is_synced becomes true'
UPDATE bcas_test.sync_access_inbox_device SET is_synced = true, processing_status = 3, processed_at = now()
WHERE request_id = 'acc-10-unsynced';
SELECT bcas_test.t_assert(bcas_test.t_partition('acc', '10-unsynced') = 'bcas_test.sync_access_inbox_device_synced_20261024', 'row moved to its day partition');

-- ----- 3. First cleanup: retention 15 -> days before 2026-10-19 go -------------------
\echo '== 3. cleanup with retention 15'
SELECT * FROM bcas_retention.preview();
CALL bcas_retention.run_maintenance();

SELECT bcas_test.t_assert(bcas_test.t_counts(p, '45-synced') = '0/0/0', p || ': 45-day synced row, its outbox rows and payload removed'),
       bcas_test.t_assert(bcas_test.t_counts(p, '20-synced') = '0/0/0', p || ': 20-day synced row, its outbox rows and payload removed'),
       bcas_test.t_assert(bcas_test.t_counts(p, '45-unsynced') = '1/1/1', p || ': 45-day UNsynced row kept with outbox and payload'),
       bcas_test.t_assert(bcas_test.t_counts(p, '14-synced') = '1/2/1', p || ': 14-day synced row kept'),
       bcas_test.t_assert(bcas_test.t_counts(p, '10-synced') = '1/2/1', p || ': 10-day synced row kept'),
       bcas_test.t_assert(bcas_test.t_counts(p, '0-synced') = '1/2/1', p || ': today synced row kept')
FROM unnest(ARRAY['acc', 'hb', 'dev', 'cen']) p;
SELECT bcas_test.t_assert(count(*) = 1, 'outbox row without inbox untouched') FROM bcas_test.sync_outbox_central WHERE error_message = 'orphan';
SELECT bcas_test.t_assert(count(*) = 1, 'key_management untouched') FROM bcas_test.key_management;
SELECT bcas_test.t_assert(NOT EXISTS (SELECT 1 FROM bcas_retention.attached_days('bcas_test', 'sync_inbox_device') WHERE day < '2026-10-19'),
                          'no synced day before the cutoff is attached');
SELECT bcas_test.t_assert(last_cleanup_on = '2026-11-03', 'last_cleanup_on recorded') FROM bcas_retention.settings;

-- ----- 4. run_every_days: deletion waits, partition creation does not --------------
\echo '== 4. run every 3 days'
UPDATE bcas_retention.settings SET run_every_days = 3, today_override = '2026-11-05';
CALL bcas_retention.run_maintenance();
SELECT bcas_test.t_assert(bcas_test.t_counts('acc', '14-synced') = '1/2/1', '2 days after the last cleanup: nothing deleted (14-day row now past retention)');
SELECT bcas_test.t_assert(to_regclass('bcas_test.sync_access_inbox_device_synced_20261108') IS NOT NULL, 'new future day created although cleanup was not due');
UPDATE bcas_retention.settings SET today_override = '2026-11-06';
CALL bcas_retention.run_maintenance();
SELECT bcas_test.t_assert(bcas_test.t_counts('acc', '14-synced') = '0/0/0', '3 days after the last cleanup: expired day deleted');

-- ----- 5. Late sync: an old unsynced row is synced after its day was dropped ----------
\echo '== 5. late sync goes to the default partition and is purged'
UPDATE bcas_test.sync_inbox_device SET is_synced = true, processing_status = 3 WHERE request_id = 'dev-45-unsynced';
SELECT bcas_test.t_assert(bcas_test.t_partition('dev', '45-unsynced') = 'bcas_test.sync_inbox_device_synced_default', 'late-synced row is in the default partition');
CALL bcas_retention.run_maintenance(p_force => true);
SELECT bcas_test.t_assert(bcas_test.t_counts('dev', '45-unsynced') = '0/0/0', 'late-synced old row purged with its outbox and payload');
SELECT bcas_test.t_assert(bcas_test.t_counts('cen', '45-unsynced') = '1/1/1', 'central row sharing sync_payload_store untouched');

-- ----- 6. Missed days: rows parked in default get their own partition later -----------
\echo '== 6. default partition rows move into a new day'
INSERT INTO bcas_test.sync_heartbeat_inbox_device (created_at, created_by, updated_at, updated_by, entity_type, sync_type, processed, received_at, is_synced, request_id)
VALUES (now(), 't', now(), 't', 'DEVICE_HEARTBEAT_SYNC', 1, true, '2026-11-12 08:00', true, 'hb-future');
SELECT bcas_test.t_assert(bcas_test.t_partition('hb', 'future') = 'bcas_test.sync_heartbeat_inbox_device_synced_default', 'row of a day without partition waits in default');
UPDATE bcas_retention.settings SET today_override = '2026-11-10';
CALL bcas_retention.run_maintenance();
SELECT bcas_test.t_assert(bcas_test.t_partition('hb', 'future') = 'bcas_test.sync_heartbeat_inbox_device_synced_20261112', 'row moved from default into its new day partition');

-- ----- 7. Retention per table ---------------------------------------------------------
\echo '== 7. heartbeat retention 2 days, others unchanged'
UPDATE bcas_retention.managed_table SET retention_days = 2 WHERE table_name = 'sync_heartbeat_inbox_device';
CALL bcas_retention.run_maintenance(p_force => true);
SELECT bcas_test.t_assert(bcas_test.t_counts('hb', '0-synced') = '0/0/0', 'heartbeat synced row of 2026-11-03 removed with retention 2');
SELECT bcas_test.t_assert(bcas_test.t_counts('acc', '0-synced') = '1/2/1', 'access row of the same day kept (retention 15)');
SELECT bcas_test.t_assert(bcas_test.t_counts('hb', '0-unsynced') = '1/1/1', 'heartbeat unsynced row kept');

-- ----- 8. Relations are consistent ----------------------------------------------------
\echo '== 8. no dangling references'
CREATE FUNCTION bcas_test.t_dangling(p_inbox text, p_outbox text) RETURNS bigint LANGUAGE plpgsql AS $$
DECLARE v bigint;
BEGIN
    EXECUTE format('SELECT count(*) FROM bcas_test.%I o WHERE o.entity_id IS NOT NULL
                    AND NOT EXISTS (SELECT 1 FROM bcas_test.%I i WHERE i.sync_id = o.entity_id)', p_outbox, p_inbox) INTO v;
    RETURN v;
END $$;
SELECT bcas_test.t_assert(bcas_test.t_dangling(inbox, outbox) = 0, outbox || ': every outbox row still has its inbox row')
FROM bcas_test.t_map;
SELECT bcas_test.t_assert(count(*) = 0, 'every removed inbox row lost all its outbox rows and its payload')
FROM bcas_test.t_rows r WHERE bcas_test.t_counts(r.prefix, r.tag) LIKE '0/%' AND bcas_test.t_counts(r.prefix, r.tag) <> '0/0/0';
SELECT * FROM bcas_retention.status WHERE table_name = 'sync_heartbeat_inbox_device';
SELECT action, count(*) FROM bcas_retention.action_log GROUP BY 1 ORDER BY 1;

-- ----- 9. Rollback --------------------------------------------------------------------
\echo '== 9. rollback to normal tables'
CREATE TEMP TABLE before_rollback AS
SELECT (SELECT count(*) FROM bcas_test.sync_access_inbox_device) acc, (SELECT count(*) FROM bcas_test.sync_inbox_central) cen;
\ir ../04_rollback_inbox_tables.sql
SET client_min_messages = warning;
SELECT bcas_test.t_assert(count(*) = 0, 'no inbox is partitioned any more')
FROM pg_partitioned_table WHERE partrelid::regclass::text LIKE 'bcas_test.%';
SELECT bcas_test.t_assert(acc = (SELECT count(*) FROM bcas_test.sync_access_inbox_device)
                      AND cen = (SELECT count(*) FROM bcas_test.sync_inbox_central), 'rows kept by the rollback') FROM before_rollback;
SELECT bcas_test.t_assert(count(*) = 4, 'original unique constraints restored by name')
FROM pg_constraint WHERE conname IN ('uk7x1inboxdevice', 'uk7x2accessinbox', 'uk7x3hbinbox', 'uk7x4inboxcentral');
SELECT bcas_test.t_assert(count(*) = 4, 'original payload foreign keys restored by name')
FROM pg_constraint WHERE conname IN ('fk1inboxdevicepayload', 'fk2accessinboxpayload', 'fk3hbinboxpayload', 'fk4inboxcentralpayload');
SELECT bcas_test.t_add('acc', 'new-after-rollback', 0, false) > :new_id AS ok \gset
SELECT bcas_test.t_assert(:'ok'::boolean, 'insert after rollback continues the numbering');

\echo
\echo 'ALL TESTS PASSED'
