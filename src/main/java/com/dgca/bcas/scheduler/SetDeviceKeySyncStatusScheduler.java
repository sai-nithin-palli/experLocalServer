package com.dgca.bcas.scheduler;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import com.dgca.bcas.dto.request.SetDeviceKeyCentralRequest;
import com.dgca.bcas.dto.request.SetDeviceKeySyncStatusRequestDTO;
import com.dgca.bcas.dto.response.SetDeviceKeySyncStatusResponseDTO;
import com.dgca.bcas.entity.sync.SyncInboxDevice;
import com.dgca.bcas.entity.sync.SyncOutboxCentral;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.exception.CentralServerUnavailableException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.SetDeviceKeySyncStatusSchedulerService;
import com.dgca.bcas.service.SyncIngestionService;
import com.dgca.bcas.service.SyncPreConditionService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class SetDeviceKeySyncStatusScheduler {
    private static final Logger keySyncLogger = FlowLoggers.keySync(SetDeviceKeySyncStatusScheduler.class);

    private final SetDeviceKeySyncStatusSchedulerService schedulerService;
    private final ObjectMapper objectMapper;
    private final SyncIngestionService syncIngestionService;

    private final SignedRestClient signedRestClient;
    private final SyncPreConditionService syncPreConditionService;

    @Value("${central.server.device-key-sync.url}")
    private String deviceKeySyncUrl;

    private static final String DEVICE_KEY_SYNC_STATUS = "DEVICE_KEY_SYNC_STATUS";
    private static final String SOURCE_SCHEDULER = "SetDeviceKeySyncStatusScheduler";

    @Scheduled(fixedDelayString = "${device.key.sync.delay}")
    public void scheduleDeviceKeySync() {
        try (LogContext.Scope s = LogContext.open(LogContext.KEY_SYNC, LogContext.LOCAL_TO_CENTRAL, LogContext.newId("KEY-RUN"))) {
            keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));
            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());
            try {
                processReceivedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {

                keySyncLogger.warn(
                        "[SetDeviceKeySyncStatusScheduler] Central server unavailable during RECEIVED phase. Skipping FAILED retry phase.");
                return;
            }
            try {
                processFailedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                keySyncLogger.warn("[SetDeviceKeySyncStatusScheduler] Central server unavailable during FAILED retry phase.");
            }
            keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReceivedRecords(LocalDateTime cutoff) {
        keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] Processing RECEIVED records");
        long lastSyncId = 0L;
        List<SyncInboxDevice> batch = schedulerService.fetchByStatus(
                ProcessingStatus.RECEIVED,
                cutoff,
                DEVICE_KEY_SYNC_STATUS,
                lastSyncId);
        while (!batch.isEmpty()) {
            keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] Processing {} RECEIVED records", batch.size());
            int deferred = 0;
            for (SyncInboxDevice inbox : batch) {
                lastSyncId = inbox.getSyncId();
                if (!processInboxRecord(inbox)) {
                    deferred++;
                }
            }
            if (deferred > 0) {
                keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] {} of {} records deferred; retried next tick", deferred, batch.size());
            }
            batch = schedulerService.fetchByStatus(
                    ProcessingStatus.RECEIVED,
                    cutoff,
                    DEVICE_KEY_SYNC_STATUS,
                    lastSyncId);
        }
        keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] RECEIVED phase completed.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {
        keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] Processing FAILED records");
        List<SyncInboxDevice> batch = schedulerService.fetchByStatus(
                ProcessingStatus.FAILED,
                cutoff,
                DEVICE_KEY_SYNC_STATUS,
                0L);
        if (batch.isEmpty()) {
            keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] No FAILED records found.");
            return;
        }
        keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] Retrying {} FAILED records", batch.size());
        for (SyncInboxDevice inbox : batch) {
            processInboxRecord(inbox);
        }
        keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] FAILED retry completed.");
    }

    private boolean processInboxRecord(SyncInboxDevice inbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.KEY_SYNC, LogContext.LOCAL_TO_CENTRAL, LogContext.idOr(inbox.getRequestId(), "KEY", inbox.getSyncId()))) {
            keySyncLogger.info("[SetDeviceKeySyncStatusScheduler] Processing SyncId={}", inbox.getSyncId());
            SyncOutboxCentral outbox = null;
            try {
                if (!syncPreConditionService.isDestinationReadyForKey(
                        inbox.getPayload().getEncryptionKey(),
                        KeySource.CENTRAL, inbox.getSyncId(),
                        SOURCE_SCHEDULER)) {
                    return false;
                }

                SetDeviceKeySyncStatusRequestDTO payload = objectMapper.treeToValue(
                        inbox.getPayload().getPayloadData(),
                        SetDeviceKeySyncStatusRequestDTO.class);

                outbox = schedulerService.createOutboxEntry(inbox, SOURCE_SCHEDULER);

                SetDeviceKeyCentralRequest request = SetDeviceKeyCentralRequest.builder()
                        .syncId(inbox.getSyncId())
                        .payload(payload)
                        .build();

                SetDeviceKeySyncStatusResponseDTO response = pushToCentralServer(request, outbox);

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

                keySyncLogger.error("[SetDeviceKeySyncStatusScheduler] Permanent failure for SyncId={}",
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

    private SetDeviceKeySyncStatusResponseDTO pushToCentralServer(
            SetDeviceKeyCentralRequest req, SyncOutboxCentral outbox) {

        try {

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);

            ResponseEntity<SetDeviceKeySyncStatusResponseDTO> response = signedRestClient.post(
                    deviceKeySyncUrl,
                    req.getPayload(),
                    SetDeviceKeySyncStatusResponseDTO.class,
                    KeySource.CENTRAL,
                    outbox.getPayload().getEncryptionKey().getKeyVersion());

            if (response.getBody() == null) {

                keySyncLogger.error("[SetDeviceKeySyncStatusScheduler] Central server returned null response.");

                throw new CentralServerUnavailableException(
                        "Central server returned null response for SyncId="
                                + req.getSyncId());
            }

            return response.getBody();

        } catch (HttpClientErrorException ex) {

            keySyncLogger.error(
                    "[SetDeviceKeySyncStatusScheduler] Central server rejected request (4xx) SyncId={} status={} body={}",
                    req.getSyncId(),
                    ex.getStatusCode(),
                    ex.getResponseBodyAsString());

            throw new IllegalStateException(
                    "Central server rejected request: " + ex.getStatusCode(),
                    ex);

        } catch (HttpServerErrorException ex) {

            keySyncLogger.error("[SetDeviceKeySyncStatusScheduler] Central server error (5xx) SyncId={} status={}",
                    req.getSyncId(),
                    ex.getStatusCode());

            throw new CentralServerUnavailableException(
                    "Central server 5xx error: " + ex.getStatusCode(),
                    ex);

        } catch (ResourceAccessException ex) {

            keySyncLogger.error("[SetDeviceKeySyncStatusScheduler] Could not reach central server SyncId={}",
                    req.getSyncId(),
                    ex);

            throw new CentralServerUnavailableException(
                    "Central server unreachable: " + ex.getMessage(),
                    ex);

        } catch (CentralServerUnavailableException ex) {

            throw ex;

        } catch (Exception ex) {

            keySyncLogger.error("[SetDeviceKeySyncStatusScheduler] Unexpected error during push SyncId={}",
                    req.getSyncId(),
                    ex);

            throw new CentralServerUnavailableException(
                    "Unexpected sync error: " + ex.getMessage(),
                    ex);
        }
    }
}