package com.dgca.bcas.scheduler;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import org.slf4j.Logger;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import com.dgca.bcas.dto.request.SetEncryptionKeyRequestDTO;
import com.dgca.bcas.dto.response.SetEncryptionKeyResponseDTO;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.entity.sync.KeySyncOutbox;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeySyncStatus;
import com.dgca.bcas.exception.CentralServerUnavailableException;
import com.dgca.bcas.exception.KeyNotProvisionedException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.KeySyncPushService;
import com.dgca.bcas.service.KeySyncStateService;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class KeySyncScheduler {
    private static final Logger keySyncLogger = FlowLoggers.keySync(KeySyncScheduler.class);

    private static final String SOURCE_SCHEDULER = "KeySyncScheduler";

    private final KeySyncStateService keySyncStateService;
    private final KeySyncPushService keySyncPushService;
    private final SignedRestClient signedRestClient;

    @Scheduled(fixedDelayString = "${key.sync.delay}")
    public void scheduleKeySync() {
        try (LogContext.Scope s = LogContext.open(LogContext.KEY_SYNC, LogContext.INTERNAL, LogContext.newId("KEY-RUN"))) {
            keySyncLogger.info("[KeySyncScheduler] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));

            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());

            try {
                processReadyRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                keySyncLogger.warn("[KeySyncScheduler] Destination unavailable during READY phase. " +
                        "Skipping FAILED retry phase. Will retry next tick.");
                return;
            }

            try {
                processFailedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                keySyncLogger.warn("[KeySyncScheduler] Destination unavailable during FAILED retry phase. " +
                        "Will retry next tick.");
            }

            keySyncLogger.info("[KeySyncScheduler] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReadyRecords(LocalDateTime cutoff) {
        long lastSyncId = 0L;
        List<KeySyncOutbox> batch = keySyncStateService.fetchByStatus(KeySyncStatus.READY, cutoff, lastSyncId);

        while (!batch.isEmpty()) {
            keySyncLogger.info("[KeySyncScheduler] READY phase — processing batch of {} key(s).", batch.size());
            for (KeySyncOutbox outbox : batch) {
                lastSyncId = outbox.getSyncId();
                processOutboxRecord(outbox); // throws CentralServerUnavailableException → stops run
            }
            batch = keySyncStateService.fetchByStatus(KeySyncStatus.READY, cutoff, lastSyncId);
        }
        keySyncLogger.info("[KeySyncScheduler] READY phase complete.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {
        List<KeySyncOutbox> batch = keySyncStateService.fetchByStatus(KeySyncStatus.FAILED, cutoff, 0L);

        if (batch.isEmpty()) {
            keySyncLogger.info("[KeySyncScheduler] FAILED retry phase — no keys to retry.");
            return;
        }

        keySyncLogger.info("[KeySyncScheduler] FAILED retry phase — retrying batch of {} key(s).", batch.size());
        for (KeySyncOutbox outbox : batch) {
            processOutboxRecord(outbox); // throws CentralServerUnavailableException → exits loop
        }
        keySyncLogger.info("[KeySyncScheduler] FAILED retry phase complete.");
    }

    private void processOutboxRecord(KeySyncOutbox outbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.KEY_SYNC, outbox.getDestination() == KeySource.VENDOR ? LogContext.LOCAL_TO_VENDOR : LogContext.LOCAL_TO_CENTRAL, "KEYSYNC-" + outbox.getSyncId())) {

            Long syncId = outbox.getSyncId();
            KeySource destination = outbox.getDestination();

            try {
                String targetVendor = outbox.getTargetVendorCode() != null
                        ? outbox.getTargetVendorCode()
                        : outbox.getKey().getVendorCode();

                KeyManagement transportSecret = keySyncPushService.resolveTransportSecret(
                        destination, targetVendor);

                SetEncryptionKeyRequestDTO request = keySyncPushService.buildRequest(outbox, transportSecret);

                ResponseEntity<SetEncryptionKeyResponseDTO> response = signedRestClient.post(
                        keySyncPushService.resolveUrl(destination),
                        request,
                        SetEncryptionKeyResponseDTO.class,
                        destination,
                        transportSecret.getKeyVersion());

                handleResponse(syncId, destination, response.getBody());

            } catch (HttpServerErrorException | ResourceAccessException ex) {
                // Destination is down. Mark FAILED for audit and stop the run; retried next tick.
                keySyncLogger.error("[{}] Destination {} unreachable for SyncId={}.", SOURCE_SCHEDULER, destination, syncId, ex);
                keySyncStateService.markFailed(syncId, ex.getMessage());
                throw new CentralServerUnavailableException("Key destination unavailable: " + ex.getMessage(), ex);

            } catch (HttpClientErrorException ex) {
                keySyncLogger.error("[{}] Destination {} rejected SyncId={} status={}",
                        SOURCE_SCHEDULER, destination, syncId, ex.getStatusCode());
                keySyncStateService.markFailed(syncId, "Rejected with " + ex.getStatusCode());

            } catch (KeyNotProvisionedException ex) {
                // Common during initial setup, before the transport secret is seeded via /addKey.
                keySyncLogger.warn("[{}] SyncId={} -> {} skipped: {}",
                        SOURCE_SCHEDULER, syncId, destination, ex.getMessage());
                keySyncStateService.markFailed(syncId, ex.getMessage());

            } catch (Exception ex) {
                keySyncLogger.error("[{}] Failed to push SyncId={} to {}.", SOURCE_SCHEDULER, syncId, destination, ex);
                keySyncStateService.markFailed(syncId, ex.getMessage());
            }
        }
    }

    private void handleResponse(Long syncId, KeySource destination, SetEncryptionKeyResponseDTO response) {

        if (response == null || response.getStatus() == null) {
            keySyncLogger.error("[{}] Null response from {} for SyncId={}.", SOURCE_SCHEDULER, destination, syncId);
            keySyncStateService.markFailed(syncId, "Null response from " + destination);
            return;
        }

        if ("SUCCESS".equalsIgnoreCase(response.getStatus().trim())) {
            keySyncStateService.markSynced(syncId);
            keySyncLogger.info("[{}] Key delivered to {} for SyncId={}.", SOURCE_SCHEDULER, destination, syncId);
            return;
        }

        keySyncStateService.markFailed(syncId, response.getErrorMessage());
        keySyncLogger.warn("[{}] {} returned FAILURE for SyncId={} | Error={}",
                SOURCE_SCHEDULER, destination, syncId, response.getErrorMessage());
    }
}
