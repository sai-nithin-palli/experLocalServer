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
import org.springframework.web.client.RestTemplate;

import com.dgca.bcas.dto.request.AccessLogCentralRequest;
import com.dgca.bcas.dto.request.AccessLogDTO;
import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.entity.sync.SyncAccessInboxDevice;
import com.dgca.bcas.entity.sync.SyncAccessOutboxCentral;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.exception.CentralServerUnavailableException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.AccessLogService;
import com.dgca.bcas.service.SyncIngestionService;
import com.dgca.bcas.service.SyncPreConditionService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class AccessLogSyncScheduler {
    private static final Logger accessLogLogger = FlowLoggers.accessLog(AccessLogSyncScheduler.class);

    private final AccessLogService accessLogService;
    private final ObjectMapper objectMapper;
    private final SyncIngestionService syncIngestionService;
    private final RestTemplate restTemplate;

    private final SignedRestClient signedRestClient;
    private final SyncPreConditionService syncPreConditionService;

    @Value("${central.server.access-log.url}")
    private String centralLogSyncApi;

    private static final String ENTITY_ACCESS_LOG = "ACCESS_LOG_SYNC";
    private static final String SOURCE_SCHEDULER = "AccessLogSyncScheduler";

    @Scheduled(fixedDelayString = "${access.log.sync.delay}")
    public void scheduleAccessLogSync() {
        try (LogContext.Scope s = LogContext.open(LogContext.ACCESS_LOG, LogContext.LOCAL_TO_CENTRAL, LogContext.newId("AL-RUN"))) {

            accessLogLogger.info("[AccessLogSyncScheduler] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));
            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());

            try {
                processReceivedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                accessLogLogger.warn("[AccessLogSyncScheduler] Central server unavailable during RECEIVED phase. " +
                        "Skipping FAILED retry phase. Will retry next tick.");
                return;
            }

            try {
                processFailedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                accessLogLogger.warn("[AccessLogSyncScheduler] Central server unavailable during FAILED retry phase. " +
                        "Will retry next tick.");
            }

            accessLogLogger.info("[AccessLogSyncScheduler] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReceivedRecords(LocalDateTime cutoff) {

        long lastSyncId = 0L;
        List<SyncAccessInboxDevice> batch = accessLogService.fetchByStatus(
                ProcessingStatus.RECEIVED, cutoff, ENTITY_ACCESS_LOG, lastSyncId);

        while (!batch.isEmpty()) {
            accessLogLogger.info("[AccessLogSyncScheduler] RECEIVED phase — processing batch of {} records.", batch.size());
            int deferred = 0;
            for (SyncAccessInboxDevice inbox : batch) {
                lastSyncId = inbox.getSyncId();
                if (!processInboxRecord(inbox)) {
                    deferred++;
                }
            }
            if (deferred > 0) {
                accessLogLogger.info("[AccessLogSyncScheduler] {} of {} records deferred; retried next tick", deferred, batch.size());
            }
            batch = accessLogService.fetchByStatus(ProcessingStatus.RECEIVED, cutoff, ENTITY_ACCESS_LOG, lastSyncId);
        }

        accessLogLogger.info("[AccessLogSyncScheduler] RECEIVED phase complete.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {

        List<SyncAccessInboxDevice> batch = accessLogService.fetchByStatus(
                ProcessingStatus.FAILED, cutoff, ENTITY_ACCESS_LOG, 0L);

        if (batch.isEmpty()) {
            accessLogLogger.info("[AccessLogSyncScheduler] FAILED retry phase — no records to retry.");
            return;
        }

        accessLogLogger.info("[AccessLogSyncScheduler] FAILED retry phase — retrying batch of {} records.", batch.size());

        for (SyncAccessInboxDevice inbox : batch) {
            processInboxRecord(inbox); // throws CentralServerUnavailableException → exits loop
        }

        accessLogLogger.info("[AccessLogSyncScheduler] FAILED retry phase complete.");
    }

    private boolean processInboxRecord(SyncAccessInboxDevice inbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.ACCESS_LOG, LogContext.LOCAL_TO_CENTRAL, LogContext.idOr(inbox.getRequestId(), "AL", inbox.getSyncId()))) {

            SyncAccessOutboxCentral outbox = null;

            try {
                AccessLogDTO payload = objectMapper.treeToValue(
                        inbox.getPayload().getPayloadData(),
                        AccessLogDTO.class);

                if (!syncPreConditionService.isDestinationReadyForKey(
                        inbox.getPayload().getEncryptionKey(),
                        KeySource.CENTRAL, inbox.getSyncId(),
                        SOURCE_SCHEDULER)) {
                    return false;
                }

                outbox = accessLogService.createOutboxEntry(inbox, SOURCE_SCHEDULER);

                AccessLogCentralRequest request = AccessLogCentralRequest.builder()
                        .syncId(inbox.getSyncId())
                        .payload(payload)
                        .build();

                AccessLogCentralSyncResponse response = pushToCentralServer(request, outbox);

                accessLogService.handleCentralResponse(inbox, outbox, response, SOURCE_SCHEDULER);
                return true;

            } catch (CentralServerUnavailableException ex) {
                // server is down. Mark outbox FAILED for audit, inbox unchanged.
                if (outbox != null) {
                    syncIngestionService.markAccessCentralOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                throw ex; // propagates up to processReceivedRecords / processFailedRecords → stops run

            } catch (Exception ex) {
                // Permanent failure — bad data, deserialization error, 4xx
                accessLogLogger.error("[AccessLogSyncScheduler] Permanent failure for SyncId={}. Marking FAILED and continuing.",
                        inbox.getSyncId(), ex);
                if (outbox != null) {
                    syncIngestionService.markAccessCentralOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                accessLogService.markInboxFailed(inbox.getSyncId(), ex.getMessage());
                // does NOT rethrow — continues to next record
                return true;
            }
        }
    }

    private AccessLogCentralSyncResponse pushToCentralServer(AccessLogCentralRequest req,
            SyncAccessOutboxCentral outbox) {
        try {

            // ResponseEntity<AccessLogCentralSyncResponse> response =
            // restTemplate.exchange(
            // centralLogSyncApi,
            // HttpMethod.POST,
            // request,
            // AccessLogCentralSyncResponse.class
            // );
            ResponseEntity<AccessLogCentralSyncResponse> response = signedRestClient.post(
                    centralLogSyncApi,
                    req.getPayload(),
                    AccessLogCentralSyncResponse.class,
                    KeySource.CENTRAL,
                    outbox.getPayload().getEncryptionKey().getKeyVersion());

            if (response.getBody() == null) {
                accessLogLogger.error("[AccessLogSyncScheduler] Central server returned null response. Will retry next tick.");
                throw new CentralServerUnavailableException(
                        "Central server returned null response for SyncId=" + req.getSyncId());
            }
            accessLogLogger.info("[AccessLogSyncScheduler] Signed request is sent successfully and received the response.");

            return response.getBody();

        } catch (HttpClientErrorException ex) {
            accessLogLogger.error("[AccessLogSyncScheduler] Central server rejected request (4xx) SyncId={} status={} body={}",
                    req.getSyncId(), ex.getStatusCode(), ex.getResponseBodyAsString());
            throw new IllegalStateException("Central server rejected request: " + ex.getStatusCode(), ex);

        } catch (HttpServerErrorException ex) {
            accessLogLogger.error("[AccessLogSyncScheduler] Central server error (5xx) SyncId={} status={}", req.getSyncId(),
                    ex.getStatusCode());
            throw new CentralServerUnavailableException("Central server 5xx error: " + ex.getStatusCode(), ex);

        } catch (ResourceAccessException ex) {
            accessLogLogger.error("[AccessLogSyncScheduler] Could not reach central server SyncId={}", req.getSyncId(), ex);
            throw new CentralServerUnavailableException("Central server unreachable: " + ex.getMessage(), ex);
        } catch (CentralServerUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            // Unknown
            accessLogLogger.error("[AccessLogSyncScheduler] Unexpected error during push SyncId={}", req.getSyncId(), ex);
            throw new CentralServerUnavailableException("Unexpected sync error: " + ex.getMessage(), ex);
        }

    }

}