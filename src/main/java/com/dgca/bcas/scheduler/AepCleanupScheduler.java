package com.dgca.bcas.scheduler;

import java.time.LocalDateTime;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.AEPService;

import lombok.RequiredArgsConstructor;

/**
 * Deletes old AEP rows once a day.
 * Phase 1: every outbox row older than the retention period.
 * Phase 2: synced inbox rows older than the retention period, with their outbox and payload rows.
 * Inbox rows that are not synced yet are never deleted.
 */
@Component
@RequiredArgsConstructor
public class AepCleanupScheduler {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AepCleanupScheduler.class);

    private static final String SOURCE_SCHEDULER = "AepCleanupScheduler";

    private final AEPService aepService;

    @Value("${aep.cleanup.retention.years}")
    private int retentionYears;

    @Value("${aep.cleanup.retention.months}")
    private int retentionMonths;

    @Value("${aep.cleanup.retention.days}")
    private int retentionDays;

    @Value("${aep.cleanup.batch-size}")
    private int batchSize;

    @Scheduled(cron = "${aep.cleanup.cron}")
    public void scheduleAepCleanup() {
        try (LogContext.Scope s = LogContext.open(LogContext.AEP_DEVICE, LogContext.INTERNAL, LogContext.newId("AEP-CLEAN"))) {

            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());
            aepDeviceLogger.info("[{}] Triggered at {}", SOURCE_SCHEDULER, schedulerStartTime);

            if (!isRetentionConfigValid()) {
                aepDeviceLogger.warn("[{}] Invalid retention settings years={} months={} days={} batchSize={}. Nothing deleted.",
                        SOURCE_SCHEDULER, retentionYears, retentionMonths, retentionDays, batchSize);
                return;
            }

            LocalDateTime cutoff = schedulerStartTime
                    .minusYears(retentionYears)
                    .minusMonths(retentionMonths)
                    .minusDays(retentionDays);
            aepDeviceLogger.info("[{}] Deleting rows older than {}", SOURCE_SCHEDULER, cutoff);

            try {
                deleteOutboxRecords(cutoff);
                deleteSyncedInboxRecords(cutoff);
            } catch (DataAccessException | TransactionException ex) {
                // Each batch is its own transaction, so rows already deleted stay deleted. The rest is retried on the next run.
                aepDeviceLogger.error("[{}] Cleanup stopped because of a database error. Will retry on the next run.",
                        SOURCE_SCHEDULER, ex);
            }

            aepDeviceLogger.info("[{}] Execution finished at {}", SOURCE_SCHEDULER, LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    // All of years/months/days = 0 would delete everything up to now, so it is treated as a configuration mistake.
    private boolean isRetentionConfigValid() {
        if (retentionYears < 0 || retentionMonths < 0 || retentionDays < 0) {
            return false;
        }
        if (retentionYears == 0 && retentionMonths == 0 && retentionDays == 0) {
            return false;
        }
        return batchSize > 0;
    }

    private void deleteOutboxRecords(LocalDateTime cutoff) {

        long totalDeleted = 0;
        int deleted = aepService.deleteOutboxBatch(cutoff, batchSize);

        while (deleted > 0) {
            totalDeleted += deleted;
            deleted = aepService.deleteOutboxBatch(cutoff, batchSize);
        }

        aepDeviceLogger.info("[{}] Outbox phase complete. {} row(s) deleted.", SOURCE_SCHEDULER, totalDeleted);
    }

    private void deleteSyncedInboxRecords(LocalDateTime cutoff) {

        long totalDeleted = 0;
        int deleted = aepService.deleteSyncedInboxBatch(cutoff, batchSize);

        while (deleted > 0) {
            totalDeleted += deleted;
            deleted = aepService.deleteSyncedInboxBatch(cutoff, batchSize);
        }

        aepDeviceLogger.info("[{}] Synced inbox phase complete. {} row(s) deleted with their outbox and payload rows.",
                SOURCE_SCHEDULER, totalDeleted);
    }
}
