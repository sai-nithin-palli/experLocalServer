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

import com.dgca.bcas.dto.request.AepCentralRequest;
import com.dgca.bcas.dto.request.BulkAEPSyncRequestDTO;
import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.entity.sync.SyncInboxCentral;
import com.dgca.bcas.entity.sync.SyncOutboxDevice;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.exception.DeviceUnavailableException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.AEPService;
import com.dgca.bcas.service.SyncIngestionService;
import com.dgca.bcas.service.SyncPreConditionService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class AEPSyncScheduler {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AEPSyncScheduler.class);

    private final AEPService aepService;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final SyncIngestionService syncIngestionService;
    private final SignedRestClient signedRestClient;
    private final SyncPreConditionService syncPreConditionService;

    @Value("${device.aep.url}")
    private String centralAepSyncApi;

    private static final String AEP_SYNC = "AEP_SYNC";
    private static final String SOURCE_SCHEDULER = "AEPSyncScheduler";

    @Scheduled(fixedDelayString = "${aep.sync.delay}")
    public void scheduleAepSync() {
        try (LogContext.Scope s = LogContext.open(LogContext.AEP_DEVICE, LogContext.LOCAL_TO_VENDOR, LogContext.newId("AEP-RUN"))) {

            aepDeviceLogger.info("[AEPSyncSchedular] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));
            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());

            try {
                processReceivedRecords(schedulerStartTime);
            } catch (DeviceUnavailableException ex) {
                aepDeviceLogger.warn("[AEPSyncSchedular] Device unavailable during RECEIVED phase. " +
                        "Skipping FAILED retry phase. Will retry next tick.");
                return;
            }

            try {
                processFailedRecords(schedulerStartTime);
            } catch (DeviceUnavailableException ex) {
                aepDeviceLogger.warn("[AEPSyncSchedular] Device unavailable during FAILED retry phase. " +
                        "Will retry next tick.");
            }

            aepDeviceLogger.info("[AEPSyncSchedular] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReceivedRecords(LocalDateTime cutoff) {
        long lastSyncId = 0L;
        List<SyncInboxCentral> batch = aepService.fetchByStatus(ProcessingStatus.RECEIVED, cutoff, AEP_SYNC, lastSyncId);

        while (!batch.isEmpty()) {
            aepDeviceLogger.info("[AEPSyncSchedular] RECEIVED phase — processing batch of {} records.", batch.size());
            int deferred = 0;
            for (SyncInboxCentral inbox : batch) {
                lastSyncId = inbox.getSyncId();
                if (!processInboxRecord(inbox)) {
                    deferred++;
                }
            }
            if (deferred > 0) {
                aepDeviceLogger.info("[AEPSyncSchedular] {} of {} records deferred; retried next tick", deferred, batch.size());
            }
            batch = aepService.fetchByStatus(ProcessingStatus.RECEIVED, cutoff, AEP_SYNC, lastSyncId);
        }

        aepDeviceLogger.info("[AEPSyncSchedular] RECEIVED phase complete.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {
        List<SyncInboxCentral> batch = aepService.fetchByStatus(
                ProcessingStatus.FAILED,
                cutoff,
                AEP_SYNC,
                0L);

        if (batch.isEmpty()) {
            aepDeviceLogger.info("[AEPSyncScheduler] FAILED retry phase — no records to retry.");
            return;
        }
        aepDeviceLogger.info("[AEPSyncScheduler] FAILED retry phase — retrying batch of {} records.",
                batch.size());

        for (SyncInboxCentral inbox : batch) {
            processInboxRecord(inbox);
        }
        aepDeviceLogger.info("[AEPSyncScheduler] FAILED retry phase complete.");
    }

    private boolean processInboxRecord(SyncInboxCentral inbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.AEP_DEVICE, LogContext.LOCAL_TO_VENDOR, LogContext.idOr(inbox.getRequestId(), "AEP", inbox.getSyncId()))) {

            SyncOutboxDevice outbox = null;

            try {
                if (!syncPreConditionService.isDestinationReadyForKey(
                        inbox.getPayload().getEncryptionKey(),
                        KeySource.VENDOR, inbox.getSyncId(),
                        SOURCE_SCHEDULER)) {
                    return false;
                }

                if (aepDeviceLogger.isDebugEnabled()) {
                    aepDeviceLogger.debug(
                            "[AEPSyncScheduler] Raw payload for SyncId={}:\n{}",
                            inbox.getSyncId(),
                            objectMapper.writerWithDefaultPrettyPrinter()
                                    .writeValueAsString(inbox.getPayload().getPayloadData()));
                }

                BulkAEPSyncRequestDTO payload = objectMapper.treeToValue(
                        inbox.getPayload().getPayloadData(),
                        BulkAEPSyncRequestDTO.class);

                if (aepDeviceLogger.isDebugEnabled()) {
                    aepDeviceLogger.debug(
                            "[AEPSyncScheduler] Converted payload for SyncId={}:\n{}",
                            inbox.getSyncId(),
                            objectMapper.writerWithDefaultPrettyPrinter()
                                    .writeValueAsString(payload));
                }

                outbox = aepService.createOutboxEntry(inbox);

                AepCentralRequest request = AepCentralRequest.builder()
                        .syncId(inbox.getSyncId())
                        .payload(payload)
                        .build();

                syncIngestionService.markDeviceOutboxProcessing(outbox.getSyncId());
                AccessLogCentralSyncResponse response = pushToDevice(request, outbox);

                aepService.handleDeviceResponse(inbox, outbox, response);
                return true;
            } catch (DeviceUnavailableException ex) {
                if (outbox != null) {
                    syncIngestionService.markDeviceOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                throw ex;

            } catch (Exception ex) {
                aepDeviceLogger.error("[AEPSyncSchedular] Permanent failure for SyncId={}. Marking FAILED and continuing.",
                        inbox.getSyncId(), ex);
                if (outbox != null) {
                    syncIngestionService.markDeviceOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                syncIngestionService.markCentralInboxFailed(inbox.getSyncId(), ex.getMessage());
                return true;
            }
        }
    }

    private AccessLogCentralSyncResponse pushToDevice(AepCentralRequest req, SyncOutboxDevice outbox) {
        try {
            // --------------------------------------------------------------------------------
            if (aepDeviceLogger.isDebugEnabled()) {
                aepDeviceLogger.debug("[AEPSyncSchedular] Calling Device API URL={} SyncId={} Request={}",
                        centralAepSyncApi,
                        req.getSyncId(),
                        toJsonForLog(req, "request", req.getSyncId()));
            }
            // --------------------------------------------------------------------------------

            ResponseEntity<AccessLogCentralSyncResponse> response = signedRestClient.post(
                    centralAepSyncApi,
                    req.getPayload(),
                    AccessLogCentralSyncResponse.class,
                    KeySource.VENDOR,
                    outbox.getPayload().getEncryptionKey().getKeyVersion());

            if (aepDeviceLogger.isDebugEnabled()) {
                aepDeviceLogger.debug("[AEPSyncSchedular] Response received. SyncId={} Status={} Body={}",
                        req.getSyncId(),
                        response.getStatusCode(),
                        toJsonForLog(response.getBody(), "response", req.getSyncId()));
            }
            // --------------------------------------------------------------------------------

            if (response.getBody() == null) {
                aepDeviceLogger.error("[AEPSyncSchedular] Device returned null response. Will retry next tick.");
                throw new DeviceUnavailableException("Device returned null response for SyncId=" + req.getSyncId());
            }

            return response.getBody();

        } catch (HttpClientErrorException ex) {
            aepDeviceLogger.error("[AEPSyncSchedular] Device  rejected request (4xx) SyncId={} status={} body={}",
                    req.getSyncId(), ex.getStatusCode(), ex.getResponseBodyAsString());
            throw new IllegalStateException("Device  rejected request: " + ex.getStatusCode(), ex);

        } catch (HttpServerErrorException ex) {
            aepDeviceLogger.error("[AEPSyncSchedular] Device error (5xx) SyncId={} status={}", req.getSyncId(), ex.getStatusCode());
            throw new DeviceUnavailableException("Device 5xx error: " + ex.getStatusCode(), ex);

        } catch (ResourceAccessException ex) {
            aepDeviceLogger.error("[AEPSyncSchedular] Could not reach Device SyncId={}", req.getSyncId(), ex);
            throw new DeviceUnavailableException("Device unreachable: " + ex.getMessage(), ex);
        } catch (DeviceUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            aepDeviceLogger.error("[AEPSyncSchedular] Unexpected error during push SyncId={}", req.getSyncId(), ex);
            throw new DeviceUnavailableException("Unexpected sync error: " + ex.getMessage(), ex);
        }

    }

    // Debug-only JSON dump; a serialization failure is logged and never affects the sync.
    private String toJsonForLog(Object value, String what, Long syncId) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            aepDeviceLogger.warn("[AEPSyncSchedular] Unable to serialize {} for logging. SyncId={}", what, syncId, e);
            return "<unserializable>";
        }
    }
}
