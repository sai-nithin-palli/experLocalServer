-- =============================================================================
-- TEST DATA - TEST DATABASE ONLY (used by tests/run_tests.sh)
--
--   psql -d <test db> -v base_date=2026-11-02 -f load_test_data.sql
--
-- For each of the 4 inbox tables, 12 days (base_date - 11 ... base_date), per day:
--   20 synced rows (PROCESSED, is_synced = true), every 5th with a payload
--    2 FAILED rows and 1 RECEIVED row (is_synced = false)
-- processing_status: 1 = RECEIVED, 3 = PROCESSED, 4 = FAILED (same codes as BCAS)
-- =============================================================================
\set ON_ERROR_STOP on
SET search_path = bcas_test_v4;

INSERT INTO key_management (source, vendor_code, key_version, key_type, algorithm, key_value, created_by, updated_by)
VALUES ('CENTRAL', 'TEST', 'v1', 'SECRET', 'AES', 'dGVzdA==', 'TEST', 'TEST')
ON CONFLICT DO NOTHING;

CREATE TEMP TABLE test_rows AS
SELECT d.day::date AS day, s.synced, s.status, s.tag, g
FROM generate_series(:'base_date'::date - 11, :'base_date'::date, interval '1 day') AS d(day)
CROSS JOIN (VALUES (true, 3, 'S', 20), (false, 4, 'F', 2), (false, 1, 'R', 1)) AS s(synced, status, tag, how_many)
CROSS JOIN LATERAL generate_series(1, s.how_many) AS g;

-- Payloads (one per 5th synced row) in the three payload stores.
INSERT INTO sync_payload_store (storage_type, payload_data, encryption_key_id, created_by, updated_by)
SELECT 1, jsonb_build_object('n', g), (SELECT min(key_id) FROM key_management), 'TEST', 'TEST'
FROM generate_series(1, 200) g;
INSERT INTO sync_access_payload_store (storage_type, payload_data, encryption_key_id, created_by, updated_by)
SELECT 1, jsonb_build_object('n', g), (SELECT min(key_id) FROM key_management), 'TEST', 'TEST'
FROM generate_series(1, 200) g;
INSERT INTO sync_heartbeat_payload_store (storage_type, payload_data, encryption_key_id, created_by, updated_by)
SELECT 1, jsonb_build_object('n', g), (SELECT min(key_id) FROM key_management), 'TEST', 'TEST'
FROM generate_series(1, 200) g;

INSERT INTO sync_inbox_central (source, payload_id, sync_type, entity_type, processing_status, is_synced, processed,
                                received_at, request_id, created_by, updated_by)
SELECT 'CENTRAL', CASE WHEN synced AND g % 5 = 0 THEN (SELECT min(payload_id) FROM sync_payload_store) END,
       1, 'DEVICE_SYNC', status, synced, synced,
       day + g * interval '37 minutes', 'IC-' || to_char(day, 'YYYYMMDD') || '-' || tag || g, 'TEST', 'TEST'
FROM test_rows;

INSERT INTO sync_inbox_device (entity_type, payload_id, sync_type, processed, processing_status, received_at,
                               is_synced, vendor_id, request_id, created_by, updated_by)
SELECT 'UPDATE_AEP_DEVICE_SYNC_STATUS', CASE WHEN synced AND g % 5 = 0 THEN (SELECT min(payload_id) FROM sync_payload_store) END,
       1, synced, status, day + g * interval '37 minutes', synced, 'V1',
       'ID-' || to_char(day, 'YYYYMMDD') || '-' || tag || g, 'TEST', 'TEST'
FROM test_rows;

INSERT INTO sync_access_inbox_device (entity_type, payload_id, sync_type, processed, processing_status, received_at,
                                      is_synced, vendor_id, request_id, created_by, updated_by)
SELECT 'ACCESS_LOG_SYNC', CASE WHEN synced AND g % 5 = 0 THEN (SELECT min(payload_id) FROM sync_access_payload_store) END,
       1, synced, status, day + g * interval '37 minutes', synced, 'V1',
       'AL-' || to_char(day, 'YYYYMMDD') || '-' || tag || g, 'TEST', 'TEST'
FROM test_rows;

INSERT INTO sync_heartbeat_inbox_device (entity_type, payload_id, sync_type, processed, processing_status, received_at,
                                         is_synced, vendor_id, request_id, created_by, updated_by)
SELECT 'HEARTBEAT_SYNC', CASE WHEN synced AND g % 5 = 0 THEN (SELECT min(payload_id) FROM sync_heartbeat_payload_store) END,
       1, synced, status, day + g * interval '37 minutes', synced, 'V1',
       'HB-' || to_char(day, 'YYYYMMDD') || '-' || tag || g, 'TEST', 'TEST'
FROM test_rows;

SELECT 'sync_access_inbox_device' AS table_name, count(*) AS rows,
       count(*) FILTER (WHERE is_synced) AS synced, count(*) FILTER (WHERE NOT is_synced) AS not_synced
FROM sync_access_inbox_device;
