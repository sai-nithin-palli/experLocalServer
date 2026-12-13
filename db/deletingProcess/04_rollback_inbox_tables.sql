-- =============================================================================
-- BCAS synced-data deletion: undo the conversion
--
-- Turns the 4 partitioned inbox tables back into normal tables with every row they hold now
-- and the original PRIMARY KEY / UNIQUE / FOREIGN KEY constraints. Rows already removed by
-- the retention do NOT come back (restore a backup for that). One transaction.
--
-- STOP BCAS first.
--   psql -X -v ON_ERROR_STOP=1 -v app_schema=public -h <host> -U <user> -d <db> -f 04_rollback_inbox_tables.sql
--
-- If the UNIQUE (request_id, entity_type) cannot be restored, a duplicate request got in
-- while the table was partitioned (README.md section 5); the error names it - remove the
-- duplicate and run again.
-- =============================================================================
\if :{?app_schema}
\else
    \set app_schema public
\endif

SET lock_timeout = '30s';

BEGIN;
-- Stop the daily job from creating partitions on tables that are being reverted.
UPDATE bcas_retention.managed_table SET enabled = false, updated_at = now() WHERE app_schema = :'app_schema';

SELECT * FROM bcas_retention.revert_table(:'app_schema', 'sync_access_inbox_device');
SELECT * FROM bcas_retention.revert_table(:'app_schema', 'sync_heartbeat_inbox_device');
SELECT * FROM bcas_retention.revert_table(:'app_schema', 'sync_inbox_device');
SELECT * FROM bcas_retention.revert_table(:'app_schema', 'sync_inbox_central');
COMMIT;

\echo 'Reverted. The bcas_retention schema is still there; remove it with:  DROP SCHEMA bcas_retention CASCADE;'
