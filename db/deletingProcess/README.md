# BCAS synced-data deletion (is_synced + daily partitions + detach/drop)

Your idea, applied to the real BCAS tables of branch `nithin/loggingChanges`:

1. Split each inbox table by `is_synced` (false / true).
2. Split the `true` part again: **one partition per day** of `received_at`.
3. A job **detaches and drops** synced days older than **d days** (configurable). The job is
   started daily by cron, and the deletion itself runs every **x days** (configurable).

On top of the ChatGPT test-table guide, this version also handles what the real schema
needs: the **outbox and payload rows linked to the dropped inbox rows** (FK relations), the
existing data and constraints of the Hibernate tables, late syncs, missed runs and a rollback.

| File | What it does |
|---|---|
| `00_inspect_relations.sql` | Read-only report: every FK, sizes, synced/unsynced counts, orphan checks, things that block the conversion |
| `01_install_retention_objects.sql` | Creates schema `bcas_retention`: settings, managed tables, action log, all functions/procedures. Re-runnable |
| `02_convert_inbox_tables.sql` | **One-time** conversion of the 4 inbox tables to the partition layout (one transaction) |
| `03_daily_operations.sql` | Cheat sheet: run, preview, change retention / interval, switch off |
| `04_rollback_inbox_tables.sql` | Turns the tables back into normal tables (keeps current rows, restores original keys) |
| `bcas_retention.sh` + `bcas_retention.conf` | Command line wrapper and cron installer |
| `tests/` | Hibernate-shaped copy of the schema + end-to-end test in a throwaway database |

---

## 1. Tables involved

Only tables with an `is_synced` column can be split this way. On this branch those are the
**4 inbox tables**. Outboxes and payload stores have no `is_synced`; they are cleaned **through
their relation** to the inbox row.

| Inbox (partitioned) | Outbox (cleaned by relation) | Payload store (cleaned by relation) | Flows |
|---|---|---|---|
| `sync_access_inbox_device` | `sync_access_outbox_central` | `sync_access_payload_store` | access logs |
| `sync_heartbeat_inbox_device` | `sync_heartbeat_outbox_central` | `sync_heartbeat_payload_store` | device heartbeats |
| `sync_inbox_device` | `sync_outbox_central` | `sync_payload_store` (shared) | alerts, device status, key-sync status |
| `sync_inbox_central` | `sync_outbox_device` | `sync_payload_store` (shared) | bulk AEP, device details |

Never touched: `key_management`, `key_sync_outbox`, master tables.

`is_synced` becomes `true` in `SyncIngestionService.markDeviceInboxProcessed`,
`markCentralInboxProcessed`, `markAccessDeviceInboxProcessed`, `markHeartBeatDeviceInboxProcessed`
(after the destination answered SUCCESS). It is set back to `false` only on failure paths.

## 2. Relations (why the order of deletion matters)

```
key_management (key_id) <---------------- never deleted
   ^ encryption_key_id (FK, NOT NULL)
   |
<payload_store> (payload_id)
   ^ payload_id (FK)                 ^ payload_id (FK)
   |                                 |
<inbox> (sync_id) <- - - - - - - - <outbox>.entity_id   (logical link, no FK)
  is_synced, received_at            entity_type = inbox.entity_type
                                    1 inbox row -> 1..n outbox rows (each FAILED retry + the SYNCED one)
```

* Inbox and outbox both point to the **same payload row** (`outbox.payload(inbox.getPayload())`).
* `sync_payload_store` is shared by `sync_inbox_device`, `sync_inbox_central`,
  `sync_outbox_central`, `sync_outbox_device`.
* Nothing has an FK **to** an inbox table, so the inbox can be partitioned (PostgreSQL does not
  allow an FK to point to a partitioned table unless it includes the partition columns).

So when a day of synced inbox rows goes, the job removes, **in one transaction per day**:

1. `DETACH PARTITION` the day from `<t>_synced`.
2. `DELETE` the outbox rows of those inbox rows (`payload_id` match, or `entity_id + entity_type`).
3. `DROP TABLE` the detached day (the inbox rows disappear with no DELETE, no dead tuples).
4. `DELETE` the payload rows of that day **only if no table still points to them**. The check is
   built from `pg_constraint`, so every FK to the payload store is respected automatically.

If any step fails, that day is rolled back (stays attached) and the next run tries again.

Outbox rows with no inbox (`entity_id IS NULL`, old AEP path) are never touched.

## 3. Layout after the conversion

```
sync_access_inbox_device                     PARTITION BY LIST (is_synced)
|-- sync_access_inbox_device_unsynced        false -> never dropped
`-- sync_access_inbox_device_synced          true, PARTITION BY RANGE (received_at)
    |-- sync_access_inbox_device_synced_20261102
    |-- sync_access_inbox_device_synced_20261103   one partition per day
    |-- ... today + future_days created in advance
    `-- sync_access_inbox_device_synced_default    late syncs / days without a partition
```

* `UPDATE ... SET is_synced = true` (what Hibernate does) **moves the row** automatically from
  `_unsynced` into the day of its `received_at`. Nothing changes in the Java code.
* **Late sync**: a row received 50 days ago and synced today lands in `_synced_default` (its day
  was already dropped). The job deletes old rows from the default partition with a normal DELETE
  (plus their outbox/payload). Without the default partition the application UPDATE would fail.
* **Missed runs**: if cron did not run and a day partition is missing, rows wait in the default
  partition; the next run creates the day and moves them in.

## 4. Settings (in the database, change with one UPDATE)

| Setting | Where | Default | Meaning |
|---|---|---|---|
| `retention_days` (d) | `bcas_retention.managed_table`, per table | 30 | synced days older than today - d are removed |
| `run_every_days` (x) | `bcas_retention.settings` | 1 | deletion runs every x days (partition creation still daily) |
| `future_days` | managed_table | 3 | days created in advance |
| `max_days_per_run` | managed_table | 31 | limit work per run (e.g. after lowering retention 90 -> 15) |
| `time_zone` | settings | Asia/Kolkata | must be the BCAS JVM zone (`received_at` is a LocalDateTime) |
| `lock_timeout` | settings | 5s | DETACH/DROP give up instead of blocking BCAS |
| `enabled` | both | true | switch the whole job or one table off |

Example, retention 30 on 2026-11-03: synced days 2026-10-04 .. 2026-11-03 stay, 2026-10-03 and
older are removed. Raising retention later cannot bring back days already dropped.

## 5. Things that change in the inbox tables (read before converting)

* **Primary key** becomes `(sync_id, is_synced, received_at)` (PostgreSQL rule: a PK on a
  partitioned table must contain the partition columns). `sync_id` is still unique in practice
  (sequence); `findById(syncId)` keeps working.
* **`sync_id` identity** becomes a normal sequence default with the same name
  `<t>_sync_id_seq`, continuing after the old values. Hibernate `GenerationType.IDENTITY` works with it.
* **UNIQUE (request_id, entity_type)** cannot be global any more. It is kept as a unique index on
  the `_unsynced` partition, where new requests arrive, so concurrent duplicates are still
  rejected. A repeat of a request that is **already synced** is only stopped by the
  application's idempotency check (`SyncIngestionService` looks the request up first) - same as
  today for normal traffic, but no DB backstop for that case.
* **Hibernate `ddl-auto=update` - REQUIRED app setting.** Tested with the real jar of this branch:
  on every start Hibernate drops and re-adds its UNIQUE (request_id, entity_type). On a
  partitioned table PostgreSQL rejects that with SQLSTATE `0A000`, Hikari marks the connection
  broken and **BCAS fails to start**. This line is in `src/main/resources/application.properties`
  (the prod profile inherits it). The deploy scripts start BCAS with an **external**
  `application.properties` (`--spring.config.location`), so on an already-installed server add
  it to that file too **before** starting BCAS on converted tables:

  ```properties
  spring.jpa.properties.hibernate.schema_update.unique_constraint_strategy=SKIP
  ```

  With it BCAS starts normally. Side effect: Hibernate no longer creates UNIQUE constraints on
  brand-new tables; a fresh install gets them from `db/V2__fresh_install_setEncryptionKey.sql`.
  Expected, harmless: 4 WARN lines per start "constraint fk... already exists" (Hibernate cannot
  see the FKs of a partitioned table and tries to add them again; the attempt fails, nothing changes).
* A lookup by `sync_id` alone checks every partition's index (~retention + 5 partitions). Fine for
  30-90 days; keep that in mind before setting retention to years.
* `received_at` never changes after insert, so rows never move between days.

## 6. Step by step

Replace host/user/db. Password goes in `~/.pgpass` (`host:port:db:user:password`, `chmod 600`).

**Step 1 - copy the folder to the DB server and set the connection**

```bash
vi db/deletingProcess/bcas_retention.conf      # PGHOST, PGPORT, PGDATABASE, PGUSER, APP_SCHEMA
chmod +x db/deletingProcess/bcas_retention.sh
```

**Step 2 - inspect (read only)**

```bash
./bcas_retention.sh inspect
```

Check section 8 of the report is empty (no views / triggers / FKs to inbox tables), and look at
how many FAILED unsynced rows exist (they are never dropped - see section 7).

**Step 3 - install the retention objects**

```bash
./bcas_retention.sh install
```

**Step 4 - backup, then stop BCAS**

```bash
pg_dump -h <host> -U <user> -d <db> -n <app_schema> -Fc -f bcas_before_partition.dump
```

```bash
sudo systemctl stop bcas      # or however BCAS is started on that server
```

**Step 5 - convert (one transaction, all or nothing)**

Initial retention / future days come from `RETENTION_DAYS` / `FUTURE_DAYS` in the conf.

```bash
./bcas_retention.sh convert --yes
```

**Step 6 - start BCAS and check it**

First make sure the `unique_constraint_strategy=SKIP` line from section 5 is in the
`application.properties` that BCAS really reads on that server, otherwise BCAS will not start. Then send a few requests / let the schedulers run, then:

```sql
SELECT tableoid::regclass, sync_id, is_synced, received_at
FROM sync_access_inbox_device ORDER BY sync_id DESC LIMIT 20;
```

New rows must show `..._unsynced`, synced ones `..._synced_YYYYMMDD`.

**Step 7 - drop the frozen copies once you are happy**

```sql
DROP TABLE sync_access_inbox_device_old, sync_heartbeat_inbox_device_old,
           sync_inbox_device_old, sync_inbox_central_old;
```

**Step 8 - preview and first run**

```bash
./bcas_retention.sh preview
```

```bash
./bcas_retention.sh run --force
```

**Step 9 - cron (daily, it decides itself when the deletion is due)**

```bash
./bcas_retention.sh install-cron
```

```bash
crontab -l
```

Log: `$LOG_DIR/bcas_retention.log` (every created / removed day is listed with inbox, outbox and
payload row counts; also in `bcas_retention.action_log`).

**Later - change d or x**

```bash
./bcas_retention.sh set-retention 40
```

```bash
./bcas_retention.sh set-retention 7 sync_heartbeat_inbox_device
```

```bash
./bcas_retention.sh set-interval 3
```

**Undo** (stop BCAS first; rows already dropped do not come back):

```bash
./bcas_retention.sh rollback --yes
```

## 7. Operational notes

* **Unsynced rows are never deleted** - including FAILED rows that will never sync. Check them
  with `00_inspect_relations.sql` section 5 and decide a separate rule if they pile up.
* **Disk when Central is down**: nothing syncs, so nothing is dropped; the `_unsynced`
  partitions grow. Monitor disk.
* **Payload stores are cleaned with DELETE** (they cannot be partitioned while inbox and outbox
  hold FKs to them). Autovacuum reclaims the space for reuse; the indexes created by step 5 keep
  the lookups fast.
* **Locks**: DETACH takes a short exclusive lock on `<t>_synced`. With `lock_timeout = 5s` the
  job gives up on that day instead of blocking BCAS and retries next run. Run at night.
* **Lowering retention a lot** makes many days due at once - `max_days_per_run` spreads it.
* `run_maintenance` commits after every day, so it must be called outside an explicit
  transaction (`CALL` from psql/cron is fine; not from inside `BEGIN ... COMMIT`).
* Detach/drop removes data for good. Backups (pg_dump / WAL archiving) are what lets you go back.

## 8. Testing

```bash
PGHOST=localhost PGPORT=5432 PGUSER=postgres ./tests/run_tests.sh
```

Creates database `bcas_retention_test`, builds the tables the way Hibernate does, loads rows of
different ages (synced / unsynced, with outbox retries and payloads) for all 4 inboxes, then
checks: conversion keeps every row, the sequence continues, duplicate unsynced requests are
rejected, sync moves the row, retention removes inbox + outbox + payload together and nothing
else, `run_every_days`, late syncs, missed days, per-table retention, no dangling references,
rollback. Drops the database at the end (`KEEP_DB=true` to keep it).
