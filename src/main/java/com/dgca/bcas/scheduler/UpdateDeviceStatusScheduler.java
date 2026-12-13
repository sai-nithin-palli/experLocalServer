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

import com.dgca.bcas.dto.request.UpdateDeviceStatusCentralRequest;
import com.dgca.bcas.dto.request.UpdateDeviceStatusRequestDTO;
import com.dgca.bcas.dto.response.UpdateDeviceStatusResponseDTO;
import com.dgca.bcas.entity.sync.SyncInboxDevice;
import com.dgca.bcas.entity.sync.SyncOutboxCentral;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.exception.CentralServerUnavailableException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.SyncIngestionService;
import com.dgca.bcas.service.SyncPreConditionService;
import com.dgca.bcas.service.UpdateDeviceStatusSchedulerService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class UpdateDeviceStatusScheduler {
    private static final Logger deviceStatusLogger = FlowLoggers.deviceStatus(UpdateDeviceStatusScheduler.class);

    private final UpdateDeviceStatusSchedulerService schedulerService;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final SyncIngestionService syncIngestionService;
    private final SignedRestClient signedRestClient;
    private final SyncPreConditionService syncPreConditionService;

    @Value("${central.server.update-device-status.url}")
    private String updateDeviceStatusUrl;

    private static final String UPDATE_AEP_DEVICE_SYNC_STATUS = "UPDATE_AEP_DEVICE_SYNC_STATUS";
    private static final String SOURCE_SCHEDULER = "UpdateDeviceStatusScheduler";

    @Scheduled(fixedDelayString = "${update.device.status.sync.delay}")
    public void scheduleUpdateDeviceStatusSync() {
        try (LogContext.Scope s = LogContext.open(LogContext.DEVICE_STATUS, LogContext.LOCAL_TO_CENTRAL, LogContext.newId("DS-RUN"))) {
            deviceStatusLogger.info("[UpdateDeviceStatusScheduler] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));

            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());

            try {
                processReceivedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {

                deviceStatusLogger.warn(
                        "[UpdateDeviceStatusScheduler] Central server unavailable during RECEIVED phase. Skipping FAILED retry phase.");

                return;
            }

            try {
                processFailedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {

                deviceStatusLogger.warn("[UpdateDeviceStatusScheduler] Central server unavailable during FAILED retry phase.");
            }

            deviceStatusLogger.info("[UpdateDeviceStatusScheduler] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReceivedRecords(LocalDateTime cutoff) {

        deviceStatusLogger.info("[UpdateDeviceStatusScheduler] Processing RECEIVED records");

        long lastSyncId = 0L;
        List<SyncInboxDevice> batch = schedulerService.fetchByStatus(
                ProcessingStatus.RECEIVED,
                cutoff,
                UPDATE_AEP_DEVICE_SYNC_STATUS,
                lastSyncId);

        while (!batch.isEmpty()) {

            deviceStatusLogger.info("[UpdateDeviceStatusScheduler] Processing batch of {} records", batch.size());
            int deferred = 0;
            for (SyncInboxDevice inbox : batch) {
                lastSyncId = inbox.getSyncId();
                if (!processInboxRecord(inbox)) {
                    deferred++;
                }
            }

            if (deferred > 0) {
                deviceStatusLogger.info("[UpdateDeviceStatusScheduler] {} of {} records deferred; retried next tick", deferred, batch.size());
            }

            batch = schedulerService.fetchByStatus(
                    ProcessingStatus.RECEIVED,
                    cutoff,
                    UPDATE_AEP_DEVICE_SYNC_STATUS,
                    lastSyncId);
        }

        deviceStatusLogger.info("[UpdateDeviceStatusScheduler] RECEIVED phase completed.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {

        deviceStatusLogger.info("[UpdateDeviceStatusScheduler] Processing FAILED records");

        List<SyncInboxDevice> batch = schedulerService.fetchByStatus(
                ProcessingStatus.FAILED,
                cutoff,
                UPDATE_AEP_DEVICE_SYNC_STATUS,
                0L);

        if (batch.isEmpty()) {

            deviceStatusLogger.info("[UpdateDeviceStatusScheduler] No FAILED records found.");

            return;
        }

        deviceStatusLogger.info("[UpdateDeviceStatusScheduler] Retrying {} FAILED records", batch.size());

        for (SyncInboxDevice inbox : batch) {
            processInboxRecord(inbox);
        }

        deviceStatusLogger.info("[UpdateDeviceStatusScheduler] FAILED retry completed.");
    }

    private boolean processInboxRecord(SyncInboxDevice inbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.DEVICE_STATUS, LogContext.LOCAL_TO_CENTRAL, LogContext.idOr(inbox.getRequestId(), "DS", inbox.getSyncId()))) {

            deviceStatusLogger.info("[UpdateDeviceStatusScheduler] Processing SyncId={}", inbox.getSyncId());

            SyncOutboxCentral outbox = null;

            try {
                if (!syncPreConditionService.isDestinationReadyForKey(
                        inbox.getPayload().getEncryptionKey(),
                        KeySource.CENTRAL, inbox.getSyncId(),
                        SOURCE_SCHEDULER)) {
                    return false;
                }

                UpdateDeviceStatusRequestDTO payload = objectMapper.treeToValue(
                        inbox.getPayload().getPayloadData(),
                        UpdateDeviceStatusRequestDTO.class);

                outbox = schedulerService.createOutboxEntry(
                        inbox,
                        SOURCE_SCHEDULER);

                UpdateDeviceStatusCentralRequest request = UpdateDeviceStatusCentralRequest.builder()
                        .syncId(inbox.getSyncId())
                        .payload(payload)
                        .build();

                UpdateDeviceStatusResponseDTO response = pushToCentralServer(request, outbox);

                schedulerService.handleCentralResponse(
                        inbox,
                        outbox,
                        response,
                        SOURCE_SCHEDULER);
                return true;

            } catch (CentralServerUnavailableException ex) {


                if (outbox != null) {
                    syncIngestionService.markCentralOutboxFailed(
                            outbox.getSyncId(),
                            ex.getMessage());
                }

                throw ex;

            } catch (Exception ex) {

                deviceStatusLogger.error("[UpdateDeviceStatusScheduler] Permanent failure for SyncId={}. Marking FAILED and continuing.",
                        inbox.getSyncId(), ex);

                if (outbox != null) {
                    syncIngestionService.markCentralOutboxFailed(
                            outbox.getSyncId(),
                            ex.getMessage());
                }

                schedulerService.markInboxFailed(
                        inbox.getSyncId(),
                        ex.getMessage());
                return true;
            }
        }
    }

    private UpdateDeviceStatusResponseDTO pushToCentralServer(
            UpdateDeviceStatusCentralRequest req, SyncOutboxCentral outbox) {

        try {

            ResponseEntity<UpdateDeviceStatusResponseDTO> response = signedRestClient.post(
                    updateDeviceStatusUrl,
                    req.getPayload(),
                    UpdateDeviceStatusResponseDTO.class,
                    KeySource.CENTRAL,
                    outbox.getPayload().getEncryptionKey().getKeyVersion());

            if (response.getBody() == null) {

                deviceStatusLogger.error("[UpdateDeviceStatusScheduler] Central server returned null response.");

                throw new CentralServerUnavailableException(
                        "Central server returned null response for SyncId="
                                + req.getSyncId());
            }

            return response.getBody();

        } catch (HttpClientErrorException ex) {

            deviceStatusLogger.error("[UpdateDeviceStatusScheduler] Central server rejected request (4xx) SyncId={} status={} body={}",
                    req.getSyncId(),
                    ex.getStatusCode(),
                    ex.getResponseBodyAsString());

            throw new IllegalStateException(
                    "Central server rejected request: " + ex.getStatusCode(),
                    ex);

        } catch (HttpServerErrorException ex) {

            deviceStatusLogger.error("[UpdateDeviceStatusScheduler] Central server error (5xx) SyncId={} status={}",
                    req.getSyncId(),
                    ex.getStatusCode());

            throw new CentralServerUnavailableException(
                    "Central server 5xx error: " + ex.getStatusCode(),
                    ex);

        } catch (ResourceAccessException ex) {

            deviceStatusLogger.error("[UpdateDeviceStatusScheduler] Could not reach central server SyncId={}",
                    req.getSyncId(),
                    ex);

            throw new CentralServerUnavailableException(
                    "Central server unreachable: " + ex.getMessage(),
                    ex);

        } catch (CentralServerUnavailableException ex) {

            throw ex;

        } catch (Exception ex) {

            deviceStatusLogger.error("[UpdateDeviceStatusScheduler] Unexpected error during push SyncId={}",
                    req.getSyncId(),
                    ex);

            throw new CentralServerUnavailableException(
                    "Unexpected sync error: " + ex.getMessage(),
                    ex);
        }
    }
}