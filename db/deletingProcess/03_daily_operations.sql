-- =============================================================================
-- BCAS synced-data deletion: everyday commands (copy the one you need into psql)
-- Nothing in this file runs by itself in a useful order - it is a cheat sheet.
-- =============================================================================

-- ----- Look -------------------------------------------------------------------
-- Current settings and per-table retention.
SELECT * FROM bcas_retention.settings;
SELECT app_schema, table_name, retention_days, future_days, max_days_per_run, enabled, converted_at
FROM bcas_retention.managed_table ORDER BY table_name;

-- Every partition with its day range, estimated rows and size.
SELECT * FROM bcas_retention.status;

-- What the next cleanup would remove (exact counts, read only).
SELECT * FROM bcas_retention.preview();

-- Last 50 actions (created / dropped / default purged / converted / reverted).
SELECT * FROM bcas_retention.action_log ORDER BY log_id DESC LIMIT 50;

-- Which physical partition a row is in.
-- SELECT tableoid::regclass, sync_id, is_synced, received_at FROM sync_access_inbox_device ORDER BY sync_id DESC LIMIT 20;


-- ----- Run --------------------------------------------------------------------
-- Normal run (what cron calls): creates the coming days, deletes only when due.
CALL bcas_retention.run_maintenance();

-- Delete now even if run_every_days has not passed yet.
CALL bcas_retention.run_maintenance(p_force => true);


-- ----- Change retention (d days) ---------------------------------------------------
-- All tables to 40 days. Takes effect on the next run; no partition is rebuilt.
-- Raising it cannot bring back days that were already dropped.
UPDATE bcas_retention.managed_table SET retention_days = 40, updated_at = now();

-- One table only, e.g. heartbeats 7 days.
UPDATE bcas_retention.managed_table SET retention_days = 7, updated_at = now()
WHERE table_name = 'sync_heartbeat_inbox_device';

-- Lowering a lot (e.g. 90 -> 15) makes many days due at once; max_days_per_run spreads it.
UPDATE bcas_retention.managed_table SET max_days_per_run = 10, updated_at = now();


-- ----- Change how often the deletion runs (every x days) ---------------------------
-- cron still calls the job daily (new day partitions must be created every day), but the
-- deletion part only runs when x days have passed since the last deletion.
UPDATE bcas_retention.settings SET run_every_days = 3, updated_at = now() WHERE id = 1;


-- ----- Switch off / on -------------------------------------------------------------
UPDATE bcas_retention.settings SET enabled = false, updated_at = now() WHERE id = 1;  -- whole job
UPDATE bcas_retention.managed_table SET enabled = false, updated_at = now()
WHERE table_name = 'sync_inbox_central';                                             -- one table


-- ----- Other settings --------------------------------------------------------------
-- Must match the JVM time zone of BCAS (received_at is written in that zone).
UPDATE bcas_retention.settings SET time_zone = 'Asia/Kolkata', updated_at = now() WHERE id = 1;
-- How long DETACH / DROP wait for a lock before giving up until the next run.
UPDATE bcas_retention.settings SET lock_timeout = '5s', updated_at = now() WHERE id = 1;
