-- =============================================================================
-- BCAS synced-data deletion: step 0 - look before you change anything (READ ONLY)
--
--   psql -X -v ON_ERROR_STOP=1 -v app_schema=public -h <host> -U <user> -d <db> -f 00_inspect_relations.sql
--
-- app_schema = the schema BCAS writes to (public unless the JDBC URL sets currentSchema).
-- =============================================================================
\if :{?app_schema}
\else
    \set app_schema public
\endif
\echo 'Schema:' :app_schema
SELECT version();
SELECT current_database(), current_user, now(), current_setting('TimeZone') AS db_time_zone;

\echo
\echo '1. Every foreign key between the BCAS sync / key tables (child -> parent)'
SELECT c.conrelid::regclass  AS child_table,
       a.attname             AS child_column,
       c.confrelid::regclass AS parent_table,
       c.conname             AS constraint_name,
       CASE c.confdeltype WHEN 'a' THEN 'NO ACTION' WHEN 'r' THEN 'RESTRICT' WHEN 'c' THEN 'CASCADE'
                          WHEN 'n' THEN 'SET NULL' ELSE 'SET DEFAULT' END AS on_delete,
       EXISTS (SELECT 1 FROM pg_index i WHERE i.indrelid = c.conrelid AND i.indkey[0] = c.conkey[1]) AS child_column_indexed
FROM pg_constraint c
JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
JOIN pg_namespace n ON n.oid = c.connamespace
WHERE c.contype = 'f' AND n.nspname = :'app_schema'
ORDER BY 3, 1;

\echo
\echo '2. Primary keys and unique constraints of the inbox tables'
SELECT c.conrelid::regclass AS table_name, c.conname, pg_get_constraintdef(c.oid) AS definition
FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
WHERE n.nspname = :'app_schema' AND c.contype IN ('p', 'u')
  AND c.conrelid::regclass::text ~ '(sync_inbox_central|sync_inbox_device|sync_access_inbox_device|sync_heartbeat_inbox_device)$'
ORDER BY 1, 2;

\echo
\echo '3. Size and row estimate of every sync / key table'
SELECT c.relname AS table_name,
       CASE c.relkind WHEN 'p' THEN 'partitioned' ELSE 'table' END AS kind,
       GREATEST(c.reltuples, 0)::bigint AS est_rows,
       pg_size_pretty(pg_total_relation_size(c.oid)) AS total_size
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = :'app_schema' AND c.relkind IN ('r', 'p') AND NOT c.relispartition
  AND (c.relname LIKE 'sync\_%' OR c.relname IN ('key_management', 'key_sync_outbox'))
ORDER BY pg_total_relation_size(c.oid) DESC;

\echo
\echo '4. Synced / not synced rows per inbox and their oldest / newest received_at'
SELECT 'sync_access_inbox_device' AS inbox, is_synced, count(*), min(received_at), max(received_at)
FROM :"app_schema".sync_access_inbox_device GROUP BY is_synced
UNION ALL
SELECT 'sync_heartbeat_inbox_device', is_synced, count(*), min(received_at), max(received_at)
FROM :"app_schema".sync_heartbeat_inbox_device GROUP BY is_synced
UNION ALL
SELECT 'sync_inbox_device', is_synced, count(*), min(received_at), max(received_at)
FROM :"app_schema".sync_inbox_device GROUP BY is_synced
UNION ALL
SELECT 'sync_inbox_central', is_synced, count(*), min(received_at), max(received_at)
FROM :"app_schema".sync_inbox_central GROUP BY is_synced
ORDER BY 1, 2;

\echo
\echo '5. Not-synced rows by processing_status (FAILED rows stay forever - they are never dropped)'
SELECT 'sync_access_inbox_device' AS inbox, processing_status, count(*) FROM :"app_schema".sync_access_inbox_device WHERE NOT is_synced GROUP BY 2
UNION ALL SELECT 'sync_heartbeat_inbox_device', processing_status, count(*) FROM :"app_schema".sync_heartbeat_inbox_device WHERE NOT is_synced GROUP BY 2
UNION ALL SELECT 'sync_inbox_device', processing_status, count(*) FROM :"app_schema".sync_inbox_device WHERE NOT is_synced GROUP BY 2
UNION ALL SELECT 'sync_inbox_central', processing_status, count(*) FROM :"app_schema".sync_inbox_central WHERE NOT is_synced GROUP BY 2
ORDER BY 1, 2;

\echo
\echo '6. Relation check: outbox rows whose entity_id has no inbox row (should be 0 or only old test data)'
SELECT 'sync_access_outbox_central -> sync_access_inbox_device' AS link, count(*) AS orphans
FROM :"app_schema".sync_access_outbox_central o
WHERE o.entity_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_access_inbox_device i WHERE i.sync_id = o.entity_id)
UNION ALL
SELECT 'sync_heartbeat_outbox_central -> sync_heartbeat_inbox_device', count(*)
FROM :"app_schema".sync_heartbeat_outbox_central o
WHERE o.entity_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_heartbeat_inbox_device i WHERE i.sync_id = o.entity_id)
UNION ALL
SELECT 'sync_outbox_central -> sync_inbox_device', count(*)
FROM :"app_schema".sync_outbox_central o
WHERE o.entity_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_inbox_device i WHERE i.sync_id = o.entity_id)
UNION ALL
SELECT 'sync_outbox_device -> sync_inbox_central', count(*)
FROM :"app_schema".sync_outbox_device o
WHERE o.entity_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_inbox_central i WHERE i.sync_id = o.entity_id);

\echo
\echo '7. Relation check: payload rows that no inbox and no outbox uses (removed by the job only if they belong to a dropped day)'
SELECT 'sync_access_payload_store' AS payload_table, count(*) AS unused
FROM :"app_schema".sync_access_payload_store p
WHERE NOT EXISTS (SELECT 1 FROM :"app_schema".sync_access_inbox_device i WHERE i.payload_id = p.payload_id)
  AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_access_outbox_central o WHERE o.payload_id = p.payload_id)
UNION ALL
SELECT 'sync_heartbeat_payload_store', count(*)
FROM :"app_schema".sync_heartbeat_payload_store p
WHERE NOT EXISTS (SELECT 1 FROM :"app_schema".sync_heartbeat_inbox_device i WHERE i.payload_id = p.payload_id)
  AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_heartbeat_outbox_central o WHERE o.payload_id = p.payload_id)
UNION ALL
SELECT 'sync_payload_store', count(*)
FROM :"app_schema".sync_payload_store p
WHERE NOT EXISTS (SELECT 1 FROM :"app_schema".sync_inbox_device i WHERE i.payload_id = p.payload_id)
  AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_inbox_central i WHERE i.payload_id = p.payload_id)
  AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_outbox_central o WHERE o.payload_id = p.payload_id)
  AND NOT EXISTS (SELECT 1 FROM :"app_schema".sync_outbox_device o WHERE o.payload_id = p.payload_id);

\echo
\echo '8. Things that would stop the conversion: views, triggers, foreign keys pointing TO an inbox'
SELECT 'view' AS kind, rw.ev_class::regclass::text AS object, d.refobjid::regclass::text AS uses
FROM pg_depend d JOIN pg_rewrite rw ON rw.oid = d.objid
JOIN pg_class c ON c.oid = d.refobjid JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE d.classid = 'pg_rewrite'::regclass AND rw.ev_class <> d.refobjid AND n.nspname = :'app_schema'
  AND c.relname IN ('sync_inbox_central', 'sync_inbox_device', 'sync_access_inbox_device', 'sync_heartbeat_inbox_device')
UNION ALL
SELECT 'trigger', t.tgname, t.tgrelid::regclass::text
FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE NOT t.tgisinternal AND n.nspname = :'app_schema'
  AND c.relname IN ('sync_inbox_central', 'sync_inbox_device', 'sync_access_inbox_device', 'sync_heartbeat_inbox_device')
UNION ALL
SELECT 'foreign key to inbox', c.conname, c.conrelid::regclass::text
FROM pg_constraint c JOIN pg_class p ON p.oid = c.confrelid JOIN pg_namespace n ON n.oid = p.relnamespace
WHERE c.contype = 'f' AND n.nspname = :'app_schema'
  AND p.relname IN ('sync_inbox_central', 'sync_inbox_device', 'sync_access_inbox_device', 'sync_heartbeat_inbox_device');
