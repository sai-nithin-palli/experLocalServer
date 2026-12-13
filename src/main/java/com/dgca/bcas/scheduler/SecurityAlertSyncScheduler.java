package com.dgca.bcas.scheduler;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import com.dgca.bcas.dto.request.AlertSyncRequestDTO;
import com.dgca.bcas.dto.request.AlertsLogCentralRequest;
import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.entity.sync.SyncInboxDevice;
import com.dgca.bcas.entity.sync.SyncOutboxCentral;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.exception.CentralServerUnavailableException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.SecurityAlertService;
import com.dgca.bcas.service.SyncIngestionService;
import com.dgca.bcas.service.SyncPreConditionService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class SecurityAlertSyncScheduler {
    private static final Logger alertLogger = FlowLoggers.alert(SecurityAlertSyncScheduler.class);

    private final SecurityAlertService securityAlertService;
    private final ObjectMapper objectMapper;
    private final SyncIngestionService syncIngestionService;
    private final SignedRestClient signedRestClient;
    private final SyncPreConditionService syncPreConditionService;

    @Value("${central.server.security-alert.url}")
    private String centralAlertSyncApi;

    private static final String DEVICE_SECURITY_ALERT_SYNC = "DEVICE_SECURITY_ALERT_SYNC";
    private static final String SOURCE_SCHEDULER = "SecurityAlertSyncScheduler";

    @Scheduled(fixedDelayString = "${security.log.sync.delay}")
    public void scheduleAlertSync() {
        try (LogContext.Scope s = LogContext.open(LogContext.ALERT, LogContext.LOCAL_TO_CENTRAL, LogContext.newId("SA-RUN"))) {

            alertLogger.info("[SecurityAlertSyncScheduler] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));
            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());

            try {
                processReceivedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                alertLogger.warn("[SecurityAlertSyncScheduler] Central server unavailable during RECEIVED phase. " +
                        "Skipping FAILED retry phase. Will retry next tick.");
                return;
            }

            try {
                processFailedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                alertLogger.warn("[SecurityAlertSyncScheduler] Central server unavailable during FAILED retry phase. " +
                        "Will retry next tick.");
            }

            alertLogger.info("[SecurityAlertSyncScheduler] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReceivedRecords(LocalDateTime cutoff) {
        alertLogger.info("[SecurityAlertSyncScheduler] Came to ProcessReceivedRecords");

        long lastSyncId = 0L;
        List<SyncInboxDevice> batch = securityAlertService.fetchByStatus(
                ProcessingStatus.RECEIVED, cutoff, DEVICE_SECURITY_ALERT_SYNC, lastSyncId);

        while (!batch.isEmpty()) {
            alertLogger.info("[SecurityAlertSyncScheduler] RECEIVED phase — processing batch of {} alerts.", batch.size());
            int deferred = 0;
            for (SyncInboxDevice inbox : batch) {
                lastSyncId = inbox.getSyncId();
                if (!processInboxRecord(inbox)) {
                    deferred++;
                }
            }
            if (deferred > 0) {
                alertLogger.info("[SecurityAlertSyncScheduler] {} of {} records deferred; retried next tick", deferred, batch.size());
            }
            batch = securityAlertService.fetchByStatus(ProcessingStatus.RECEIVED, cutoff, DEVICE_SECURITY_ALERT_SYNC, lastSyncId);
        }

        alertLogger.info("[SecurityAlertSyncScheduler] RECEIVED phase complete.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {
        alertLogger.info("[SecurityAlertSyncScheduler] Came to processFailedRecords");

        List<SyncInboxDevice> batch = securityAlertService.fetchByStatus(
                ProcessingStatus.FAILED, cutoff, DEVICE_SECURITY_ALERT_SYNC, 0L);

        if (batch.isEmpty()) {
            alertLogger.info("[SecurityAlertSyncScheduler] FAILED retry phase — no alerts to retry.");
            return;
        }

        alertLogger.info("[SecurityAlertSyncScheduler] FAILED retry phase — retrying batch of {} alerts.", batch.size());

        for (SyncInboxDevice inbox : batch) {
            processInboxRecord(inbox); // throws CentralServerUnavailableException → exits loop
        }

        alertLogger.info("[SecurityAlertSyncScheduler] FAILED retry phase complete.");
    }

    public boolean processInboxRecord(SyncInboxDevice inbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.ALERT, LogContext.LOCAL_TO_CENTRAL, LogContext.idOr(inbox.getTransactionId(), "SA", inbox.getSyncId()))) {
            alertLogger.info("[SecurityAlertSyncScheduler] Came to processInboxRecord for SyncId={}", inbox.getSyncId());
            SyncOutboxCentral outbox = null;

            try {
                if (!syncPreConditionService.isDestinationReadyForKey(
                        inbox.getPayload().getEncryptionKey(),
                        KeySource.CENTRAL, inbox.getSyncId(),
                        SOURCE_SCHEDULER)) {
                    return false;
                }

                AlertSyncRequestDTO payload = objectMapper.treeToValue(
                        inbox.getPayload().getPayloadData(),
                        AlertSyncRequestDTO.class);

                outbox = securityAlertService.createOutboxEntry(inbox, SOURCE_SCHEDULER);

                AlertsLogCentralRequest request = AlertsLogCentralRequest.builder()
                        .syncId(inbox.getSyncId())
                        .payload(payload)
                        .build();

                AccessLogCentralSyncResponse response = pushToCentralServer(request, outbox);

                securityAlertService.handleCentralResponse(inbox, outbox, response, SOURCE_SCHEDULER);
                return true;

            } catch (CentralServerUnavailableException ex) {
                // server is down. Mark outbox FAILED for audit, inbox unchanged.
                if (outbox != null) {
                    syncIngestionService.markCentralOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                throw ex; // propagates up to processReceivedRecords / processFailedRecords → stops run

            } catch (Exception ex) {
                // Permanent failure — bad data, deserialization error, 4xx
                alertLogger.error("[SecurityAlertSyncScheduler] Permanent failure for SyncId={}. Marking FAILED and continuing.",
                        inbox.getSyncId(), ex);
                if (outbox != null) {
                    syncIngestionService.markCentralOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                securityAlertService.markInboxFailed(inbox.getSyncId(), ex.getMessage());
                // does NOT rethrow — continues to next record
                return true;
            }
        }
    }

    private AccessLogCentralSyncResponse pushToCentralServer(AlertsLogCentralRequest req, SyncOutboxCentral outbox) {
        try {
            ResponseEntity<AccessLogCentralSyncResponse> response = signedRestClient.post(
                    centralAlertSyncApi,
                    req.getPayload(),
                    AccessLogCentralSyncResponse.class,
                    KeySource.CENTRAL,
                    outbox.getPayload().getEncryptionKey().getKeyVersion());

            if (response.getBody() == null) {
                alertLogger.error("[SecurityAlertSyncScheduler] Central server returned null response. Will retry next tick.");
                throw new CentralServerUnavailableException(
                        "Central server returned null response for SyncId=" + req.getSyncId());
            }

            return response.getBody();

        } catch (HttpClientErrorException ex) {
            alertLogger.error("[SecurityAlertSyncScheduler] Central server rejected request (4xx) SyncId={} status={} body={}",
                    req.getSyncId(), ex.getStatusCode(), ex.getResponseBodyAsString());
            throw new IllegalStateException("Central server rejected request: " + ex.getStatusCode(), ex);

        } catch (HttpServerErrorException ex) {
            alertLogger.error("[SecurityAlertSyncScheduler] Central server error (5xx) SyncId={} status={}", req.getSyncId(),
                    ex.getStatusCode());
            throw new CentralServerUnavailableException("Central server 5xx error: " + ex.getStatusCode(), ex);

        } catch (ResourceAccessException ex) {
            alertLogger.error("[SecurityAlertSyncScheduler] Could not reach central server SyncId={}", req.getSyncId(), ex);
            throw new CentralServerUnavailableException("Central server unreachable: " + ex.getMessage(), ex);
        } catch (CentralServerUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            // Unknown
            alertLogger.error("[SecurityAlertSyncScheduler] Unexpected error during push SyncId={}", req.getSyncId(), ex);
            throw new CentralServerUnavailableException("Unexpected sync error: " + ex.getMessage(), ex);
        }

    }

    // Mapping

}