-- Run AFTER migrate_old_to_setEncryptionKey.sql, application stopped.
-- Safe to re-run: run it again after adding any missing key with POST /addKey (see the check at the end).

BEGIN;

-- 1. key_management fits the new code: 'Loc_Private' is 11 chars (old column was varchar(10)),
--    and keys stored in JCEKS mode have no key_value.
ALTER TABLE key_management ALTER COLUMN key_type TYPE varchar(50);
ALTER TABLE key_management ALTER COLUMN key_value DROP NOT NULL;

-- 2. Old key types -> new key types. The new code only looks up Loc_/Cen_/Ven_ types.
UPDATE key_management SET key_type = CASE
         WHEN source = 'LOCAL_SERVER' AND key_type = 'PRIVATE' THEN 'Loc_Private'
         WHEN source = 'LOCAL_SERVER' AND key_type = 'PUBLIC'  THEN 'Loc_Public'
         WHEN source = 'CENTRAL'      AND key_type = 'PUBLIC'  THEN 'Cen_Public'
         WHEN source = 'VENDOR'       AND key_type = 'PUBLIC'  THEN 'Ven_Public'
         ELSE key_type END
 WHERE key_type IN ('PUBLIC', 'PRIVATE');

-- The new code upper-cases the vendor code before looking up the vendor's SECRET.
UPDATE key_management SET vendor_code = upper(vendor_code) WHERE vendor_code <> upper(vendor_code);

-- 3. Payloads received from CENTRAL must point at the CENTRAL secret. The migration matches on vendor_id,
--    which Central requests also carry, so it can pick the vendor's secret of the same version.
UPDATE sync_payload_store p SET encryption_key_id = c.key_id
  FROM sync_inbox_central i, key_management k, key_management c
 WHERE i.payload_id = p.payload_id
   AND k.key_id = p.encryption_key_id AND k.source <> 'CENTRAL'
   AND c.source = 'CENTRAL' AND c.key_type = 'SECRET' AND c.key_version = k.key_version;

-- 4. key_sync_outbox: every existing key is already at the other side (it was exchanged before this release).
--    Without these SYNCED rows the schedulers defer every record and never sign/send it.
--      LOCAL_SERVER + VENDOR keys  -> CENTRAL
--      LOCAL_SERVER + CENTRAL keys -> every vendor
INSERT INTO key_sync_outbox (key_id, destination, target_vendor_code, sync_status, synced_at, retry_count,
                             error_message, created_at, created_by, updated_at, updated_by)
SELECT k.key_id, d.destination, d.target_vendor_code, 'SYNCED', now(), 0,
       'MIGRATION: key already present at destination', now(), 'MIGRATION', now(), 'MIGRATION'
  FROM key_management k
  JOIN (SELECT 'CENTRAL'::varchar AS destination, NULL::varchar AS target_vendor_code
        UNION
        SELECT 'VENDOR', vendor_code FROM key_management WHERE source = 'VENDOR') d
    ON (d.destination = 'CENTRAL' AND k.source IN ('LOCAL_SERVER', 'VENDOR'))
    OR (d.destination = 'VENDOR'  AND k.source IN ('LOCAL_SERVER', 'CENTRAL'))
 WHERE k.key_type <> 'Loc_Private'
   AND NOT EXISTS (SELECT 1 FROM key_sync_outbox o
                    WHERE o.key_id = k.key_id AND o.destination = d.destination
                      AND coalesce(o.target_vendor_code, '') = coalesce(d.target_vendor_code, ''));

COMMIT;

-- 5. Check. No rows = ready. Each row = a key to add with POST /addKey, then re-run this script.
SELECT 'MISSING: ' || need AS action
  FROM (VALUES
        ('LOCAL_SERVER Loc_Private', 'LOCAL_SERVER', 'Loc_Private'),
        ('LOCAL_SERVER Loc_Public (same keyVersion as Loc_Private)', 'LOCAL_SERVER', 'Loc_Public'),
        ('CENTRAL Cen_Public', 'CENTRAL', 'Cen_Public'),
        ('CENTRAL SECRET', 'CENTRAL', 'SECRET')) r(need, src, typ)
 WHERE NOT EXISTS (SELECT 1 FROM key_management k WHERE k.source = r.src AND k.key_type = r.typ)
UNION ALL
SELECT 'MISSING: VENDOR ' || v.vendor_code || ' ' || t.typ
  FROM (SELECT DISTINCT vendor_code FROM key_management WHERE source = 'VENDOR') v
 CROSS JOIN (VALUES ('Ven_Public'), ('SECRET')) t(typ)
 WHERE NOT EXISTS (SELECT 1 FROM key_management k
                    WHERE k.source = 'VENDOR' AND k.vendor_code = v.vendor_code AND k.key_type = t.typ);
