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
import com.dgca.bcas.service.AccessLogService;

import lombok.RequiredArgsConstructor;

/**
 * Deletes old access-log rows once a day.
 * Phase 1: every outbox row older than the retention period.
 * Phase 2: synced inbox rows older than the retention period, with their outbox and payload rows.
 * Inbox rows that are not synced yet are never deleted.
 */
@Component
@RequiredArgsConstructor
public class AccessLogCleanupScheduler {
    private static final Logger accessLogLogger = FlowLoggers.accessLog(AccessLogCleanupScheduler.class);

    private static final String SOURCE_SCHEDULER = "AccessLogCleanupScheduler";

    private final AccessLogService accessLogService;

    @Value("${access.log.cleanup.retention.years}")
    private int retentionYears;

    @Value("${access.log.cleanup.retention.months}")
    private int retentionMonths;

    @Value("${access.log.cleanup.retention.days}")
    private int retentionDays;

    @Value("${access.log.cleanup.batch-size}")
    private int batchSize;

    @Scheduled(cron = "${access.log.cleanup.cron}")
    public void scheduleAccessLogCleanup() {
        try (LogContext.Scope s = LogContext.open(LogContext.ACCESS_LOG, LogContext.INTERNAL, LogContext.newId("AL-CLEAN"))) {

            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());
            accessLogLogger.info("[{}] Triggered at {}", SOURCE_SCHEDULER, schedulerStartTime);

            if (!isRetentionConfigValid()) {
                accessLogLogger.warn("[{}] Invalid retention settings years={} months={} days={} batchSize={}. Nothing deleted.",
                        SOURCE_SCHEDULER, retentionYears, retentionMonths, retentionDays, batchSize);
                return;
            }

            LocalDateTime cutoff = schedulerStartTime
                    .minusYears(retentionYears)
                    .minusMonths(retentionMonths)
                    .minusDays(retentionDays);
            accessLogLogger.info("[{}] Deleting rows older than {}", SOURCE_SCHEDULER, cutoff);

            try {
                deleteOutboxRecords(cutoff);
                deleteSyncedInboxRecords(cutoff);
            } catch (DataAccessException | TransactionException ex) {
                // Each batch is its own transaction, so rows already deleted stay deleted. The rest is retried on the next run.
                accessLogLogger.error("[{}] Cleanup stopped because of a database error. Will retry on the next run.",
                        SOURCE_SCHEDULER, ex);
            }

            accessLogLogger.info("[{}] Execution finished at {}", SOURCE_SCHEDULER, LocalDateTime.now(ZoneId.systemDefault()));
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
        int deleted = accessLogService.deleteOutboxBatch(cutoff, batchSize);

        while (deleted > 0) {
            totalDeleted += deleted;
            deleted = accessLogService.deleteOutboxBatch(cutoff, batchSize);
        }

        accessLogLogger.info("[{}] Outbox phase complete. {} row(s) deleted.", SOURCE_SCHEDULER, totalDeleted);
    }

    private void deleteSyncedInboxRecords(LocalDateTime cutoff) {

        long totalDeleted = 0;
        int deleted = accessLogService.deleteSyncedInboxBatch(cutoff, batchSize);

        while (deleted > 0) {
            totalDeleted += deleted;
            deleted = accessLogService.deleteSyncedInboxBatch(cutoff, batchSize);
        }

        accessLogLogger.info("[{}] Synced inbox phase complete. {} row(s) deleted with their outbox and payload rows.",
                SOURCE_SCHEDULER, totalDeleted);
    }
}
