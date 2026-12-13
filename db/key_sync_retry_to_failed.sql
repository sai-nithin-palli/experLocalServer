-- Run once after deploying the KeySyncScheduler change (FAILED rows retried every tick, like the
-- other schedulers). The scheduler no longer reads RETRY or PROCESSING rows, so move them to FAILED
-- and the FAILED phase picks them up on the next run. Safe to re-run.

UPDATE key_sync_outbox
   SET sync_status = 'FAILED',
       next_retry_at = NULL
 WHERE sync_status IN ('RETRY', 'PROCESSING');
