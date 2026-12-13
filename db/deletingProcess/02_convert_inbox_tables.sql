-- =============================================================================
-- BCAS synced-data deletion: step 2 - ONE-TIME conversion of the 4 inbox tables
--
-- BEFORE: take a backup (pg_dump) and STOP BCAS. The conversion locks each table and copies
-- every row. All 4 tables are converted in ONE transaction: if anything fails, nothing changed.
--
--   psql -X -v ON_ERROR_STOP=1 -v app_schema=public -v retention_days=30 -v future_days=3 \
--        -h <host> -U <user> -d <db> -f 02_convert_inbox_tables.sql
--
-- Needs 01_install_retention_objects.sql first. Running it again is safe: tables that are
-- already partitioned are skipped.
-- =============================================================================
\if :{?app_schema}
\else
    \set app_schema public
\endif
\if :{?retention_days}
\else
    \set retention_days 30
\endif
\if :{?future_days}
\else
    \set future_days 3
\endif
\echo 'Schema:' :app_schema ' retention_days:' :retention_days ' future_days:' :future_days

SET lock_timeout = '30s';

BEGIN;

-- Which inbox goes with which outbox and payload store (README.md section 2).
-- ON CONFLICT keeps a retention you already changed.
INSERT INTO bcas_retention.managed_table
    (app_schema, table_name, outbox_table, payload_table, retention_days, future_days)
VALUES
    (:'app_schema', 'sync_access_inbox_device',    'sync_access_outbox_central',    'sync_access_payload_store',    :retention_days, :future_days),
    (:'app_schema', 'sync_heartbeat_inbox_device', 'sync_heartbeat_outbox_central', 'sync_heartbeat_payload_store', :retention_days, :future_days),
    (:'app_schema', 'sync_inbox_device',           'sync_outbox_central',           'sync_payload_store',           :retention_days, :future_days),
    (:'app_schema', 'sync_inbox_central',          'sync_outbox_device',            'sync_payload_store',           :retention_days, :future_days)
ON CONFLICT (app_schema, table_name) DO NOTHING;

-- FK columns are not indexed by PostgreSQL. The cleanup looks up outbox rows by payload_id
-- and entity_id, so index them (cheap, also helps the schedulers).
CREATE INDEX IF NOT EXISTS sync_access_outbox_central_payload_id_idx    ON :"app_schema".sync_access_outbox_central (payload_id);
CREATE INDEX IF NOT EXISTS sync_access_outbox_central_entity_idx        ON :"app_schema".sync_access_outbox_central (entity_id, entity_type);
CREATE INDEX IF NOT EXISTS sync_heartbeat_outbox_central_payload_id_idx ON :"app_schema".sync_heartbeat_outbox_central (payload_id);
CREATE INDEX IF NOT EXISTS sync_heartbeat_outbox_central_entity_idx     ON :"app_schema".sync_heartbeat_outbox_central (entity_id, entity_type);
CREATE INDEX IF NOT EXISTS sync_outbox_central_payload_id_idx           ON :"app_schema".sync_outbox_central (payload_id);
CREATE INDEX IF NOT EXISTS sync_outbox_central_entity_idx               ON :"app_schema".sync_outbox_central (entity_id, entity_type);
CREATE INDEX IF NOT EXISTS sync_outbox_device_payload_id_idx            ON :"app_schema".sync_outbox_device (payload_id);
CREATE INDEX IF NOT EXISTS sync_outbox_device_entity_idx                ON :"app_schema".sync_outbox_device (entity_id, entity_type);

SELECT * FROM bcas_retention.convert_table(:'app_schema', 'sync_access_inbox_device');
SELECT * FROM bcas_retention.convert_table(:'app_schema', 'sync_heartbeat_inbox_device');
SELECT * FROM bcas_retention.convert_table(:'app_schema', 'sync_inbox_device');
SELECT * FROM bcas_retention.convert_table(:'app_schema', 'sync_inbox_central');

COMMIT;

\echo
\echo 'Partitions now in place:'
SELECT table_name, partition_name, bound, est_rows, size FROM bcas_retention.status;

\echo
\echo 'Next: start BCAS, check that it works, then drop the frozen copies (README.md step 7):'
\echo '  DROP TABLE <schema>.sync_access_inbox_device_old, <schema>.sync_heartbeat_inbox_device_old,'
\echo '             <schema>.sync_inbox_device_old, <schema>.sync_inbox_central_old;'
