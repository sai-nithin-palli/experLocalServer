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

import com.dgca.bcas.dto.request.AirportDeviceRequest;
import com.dgca.bcas.dto.request.AirportSyncRequestDTO;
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
public class AirportSyncScheduler {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AirportSyncScheduler.class);

    private final AEPService aepService;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final SyncIngestionService syncIngestionService;
    private final SignedRestClient signedRestClient;
    private final SyncPreConditionService syncPreConditionService;

    @Value("${device.airportDetails.url}")
    private String deviceAirportSyncApi;

    private static final String AIRPORT_DETAILS_SYNC = "AIRPORT_DETAILS_SYNC";
    private static final String SOURCE_SCHEDULER = "AirportSyncScheduler";

    @Scheduled(fixedDelayString = "${airportDetails.sync.delay}")
    public void scheduleAirportDetailsSync() {
        try (LogContext.Scope s = LogContext.open(LogContext.AEP_DEVICE, LogContext.LOCAL_TO_VENDOR, LogContext.newId("AIR-RUN"))) {

            aepDeviceLogger.info("[AirportSyncScheduler] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));
            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());

            try {
                processReceivedRecords(schedulerStartTime);
            } catch (DeviceUnavailableException ex) {
                aepDeviceLogger.warn("[AirportSyncScheduler] Device unavailable during RECEIVED phase. " +
                        "Skipping FAILED retry phase. Will retry next tick.");
                return;
            }

            try {
                processFailedRecords(schedulerStartTime);
            } catch (DeviceUnavailableException ex) {
                aepDeviceLogger.warn("[AirportSyncScheduler] Device unavailable during FAILED retry phase. " +
                        "Will retry next tick.");
            }

            aepDeviceLogger.info("[AirportSyncScheduler] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReceivedRecords(LocalDateTime cutoff) {
        long lastSyncId = 0L;
        List<SyncInboxCentral> batch = aepService.fetchByStatus(ProcessingStatus.RECEIVED, cutoff, AIRPORT_DETAILS_SYNC, lastSyncId);

        while (!batch.isEmpty()) {
            aepDeviceLogger.info("[AirportSyncScheduler] RECEIVED phase — processing batch of {} records.", batch.size());
            int deferred = 0;
            for (SyncInboxCentral inbox : batch) {
                lastSyncId = inbox.getSyncId();
                if (!processInboxRecord(inbox)) {
                    deferred++;
                }
            }
            if (deferred > 0) {
                aepDeviceLogger.info("[AirportSyncScheduler] {} of {} records deferred; retried next tick", deferred, batch.size());
            }
            batch = aepService.fetchByStatus(ProcessingStatus.RECEIVED, cutoff, AIRPORT_DETAILS_SYNC, lastSyncId);
        }

        aepDeviceLogger.info("[AirportSyncScheduler] RECEIVED phase complete.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {
        List<SyncInboxCentral> batch = aepService.fetchByStatus(
                ProcessingStatus.FAILED,
                cutoff,
                AIRPORT_DETAILS_SYNC,
                0L);

        if (batch.isEmpty()) {
            aepDeviceLogger.info("[AirportSyncScheduler] FAILED retry phase — no records to retry.");
            return;
        }
        aepDeviceLogger.info("[AirportSyncScheduler] FAILED retry phase — retrying batch of {} records.",
                batch.size());

        for (SyncInboxCentral inbox : batch) {
            processInboxRecord(inbox);
        }
        aepDeviceLogger.info("[AirportSyncScheduler] FAILED retry phase complete.");
    }

    private boolean processInboxRecord(SyncInboxCentral inbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.AEP_DEVICE, LogContext.LOCAL_TO_VENDOR, LogContext.idOr(inbox.getRequestId(), "AIR", inbox.getSyncId()))) {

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
                            "[AirportSyncScheduler] Raw payload for SyncId={}:\n{}",
                            inbox.getSyncId(),
                            objectMapper.writerWithDefaultPrettyPrinter()
                                    .writeValueAsString(inbox.getPayload().getPayloadData()));
                }

                AirportSyncRequestDTO payload = objectMapper.treeToValue(
                        inbox.getPayload().getPayloadData(),
                        AirportSyncRequestDTO.class);

                if (aepDeviceLogger.isDebugEnabled()) {
                    aepDeviceLogger.debug(
                            "[AirportSyncScheduler] Converted payload for SyncId={}:\n{}",
                            inbox.getSyncId(),
                            objectMapper.writerWithDefaultPrettyPrinter()
                                    .writeValueAsString(payload));
                }

                outbox = aepService.createOutboxEntry(inbox);

                AirportDeviceRequest request = AirportDeviceRequest.builder()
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
                aepDeviceLogger.error("[AirportSyncScheduler] Permanent failure for SyncId={}. Marking FAILED and continuing.",
                        inbox.getSyncId(), ex);
                if (outbox != null) {
                    syncIngestionService.markDeviceOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                syncIngestionService.markCentralInboxFailed(inbox.getSyncId(), ex.getMessage());
                return true;
            }
        }
    }

    private AccessLogCentralSyncResponse pushToDevice(AirportDeviceRequest req, SyncOutboxDevice outbox) {
        try {
            // --------------------------------------------------------------------------------
            if (aepDeviceLogger.isDebugEnabled()) {
                aepDeviceLogger.debug("[AirportSyncScheduler] Calling Device API URL={} SyncId={} Request={}",
                        deviceAirportSyncApi,
                        req.getSyncId(),
                        toJsonForLog(req, "request", req.getSyncId()));
            }
            // --------------------------------------------------------------------------------

            ResponseEntity<AccessLogCentralSyncResponse> response = signedRestClient.post(
                    deviceAirportSyncApi,
                    req.getPayload(),
                    AccessLogCentralSyncResponse.class,
                    KeySource.VENDOR,
                    outbox.getPayload().getEncryptionKey().getKeyVersion());

            if (aepDeviceLogger.isDebugEnabled()) {
                aepDeviceLogger.debug("[AirportSyncScheduler] Response received. SyncId={} Status={} Body={}",
                        req.getSyncId(),
                        response.getStatusCode(),
                        toJsonForLog(response.getBody(), "response", req.getSyncId()));
            }
            // --------------------------------------------------------------------------------

            if (response.getBody() == null) {
                aepDeviceLogger.error("[AirportSyncScheduler] Device returned null response. Will retry next tick.");
                throw new DeviceUnavailableException("Device returned null response for SyncId=" + req.getSyncId());
            }

            return response.getBody();

        } catch (HttpClientErrorException ex) {
            aepDeviceLogger.error("[AirportSyncScheduler] Device  rejected request (4xx) SyncId={} status={} body={}",
                    req.getSyncId(), ex.getStatusCode(), ex.getResponseBodyAsString());
            throw new IllegalStateException("Device  rejected request: " + ex.getStatusCode(), ex);

        } catch (HttpServerErrorException ex) {
            aepDeviceLogger.error("[AirportSyncScheduler] Device error (5xx) SyncId={} status={}", req.getSyncId(), ex.getStatusCode());
            throw new DeviceUnavailableException("Device 5xx error: " + ex.getStatusCode(), ex);

        } catch (ResourceAccessException ex) {
            aepDeviceLogger.error("[AirportSyncScheduler] Could not reach Device SyncId={}", req.getSyncId(), ex);
            throw new DeviceUnavailableException("Device unreachable: " + ex.getMessage(), ex);
        } catch (DeviceUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            aepDeviceLogger.error("[AirportSyncScheduler] Unexpected error during push SyncId={}", req.getSyncId(), ex);
            throw new DeviceUnavailableException("Unexpected sync error: " + ex.getMessage(), ex);
        }

    }

    // Debug-only JSON dump; a serialization failure is logged and never affects the sync.
    private String toJsonForLog(Object value, String what, Long syncId) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            aepDeviceLogger.warn("[AirportSyncScheduler] Unable to serialize {} for logging. SyncId={}", what, syncId, e);
            return "<unserializable>";
        }
    }
}
