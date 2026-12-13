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

import com.dgca.bcas.dto.request.DeviceHeartBeatCentralRequest;
import com.dgca.bcas.dto.request.DeviceHeartBeatRequestDTO;
import com.dgca.bcas.dto.response.DeviceHeartBeatResponseDTO;
import com.dgca.bcas.entity.sync.SyncHeartbeatInboxDevice;
import com.dgca.bcas.entity.sync.SyncHeartbeatOutboxCentral;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.exception.CentralServerUnavailableException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.DeviceHeartBeatSchedulerService;
import com.dgca.bcas.service.SyncIngestionService;
import com.dgca.bcas.service.SyncPreConditionService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class DeviceHeartBeatSyncScheduler {
    private static final Logger heartbeatLogger = FlowLoggers.heartbeat(DeviceHeartBeatSyncScheduler.class);

    private final DeviceHeartBeatSchedulerService deviceHeartBeatSchedulerService;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final SyncIngestionService syncIngestionService;
    private final SignedRestClient signedRestClient;
    private final SyncPreConditionService syncPreConditionService;

    @Value("${central.server.device-heartbeat.url}")
    private String deviceHeartBeatUrl;

    private static final String DEVICE_HEARTBEAT_SYNC = "DEVICE_HEARTBEAT_SYNC";
    private static final String SOURCE_SCHEDULER = "DeviceHeartBeatSyncScheduler";

    @Scheduled(fixedDelayString = "${device.heartbeat.sync.delay}")
    public void scheduleDeviceHeartBeatSync() {
        try (LogContext.Scope s = LogContext.open(LogContext.HEARTBEAT, LogContext.LOCAL_TO_CENTRAL, LogContext.newId("HB-RUN"))) {
            heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] Triggered at {}", LocalDateTime.now(ZoneId.systemDefault()));
            LocalDateTime schedulerStartTime = LocalDateTime.now(ZoneId.systemDefault());

            try {
                processReceivedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                heartbeatLogger.warn(
                        "[DeviceHeartBeatSyncScheduler] Central server unavailable during RECEIVED phase. Skipping FAILED phase.");
                return;
            }

            try {
                processFailedRecords(schedulerStartTime);
            } catch (CentralServerUnavailableException ex) {
                heartbeatLogger.warn("[DeviceHeartBeatSyncScheduler] Central server unavailable during FAILED retry phase.");
            }

            heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] Execution finished at {}", LocalDateTime.now(ZoneId.systemDefault()));
        }
    }

    private void processReceivedRecords(LocalDateTime cutoff) {
        heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] Processing RECEIVED records");
        long lastSyncId = 0L;
        List<SyncHeartbeatInboxDevice> batch = deviceHeartBeatSchedulerService.fetchByStatus(ProcessingStatus.RECEIVED,
                cutoff,
                DEVICE_HEARTBEAT_SYNC,
                lastSyncId);

        while (!batch.isEmpty()) {
            heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] Processing {} RECEIVED records", batch.size());
            int deferred = 0;
            for (SyncHeartbeatInboxDevice inbox : batch) {
                lastSyncId = inbox.getSyncId();
                if (!processInboxRecord(inbox)) {
                    deferred++;
                }
            }
            if (deferred > 0) {
                heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] {} of {} records deferred; retried next tick", deferred, batch.size());
            }
            batch = deviceHeartBeatSchedulerService.fetchByStatus(ProcessingStatus.RECEIVED, cutoff,
                    DEVICE_HEARTBEAT_SYNC, lastSyncId);
        }
        heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] RECEIVED processing complete.");
    }

    private void processFailedRecords(LocalDateTime cutoff) {
        heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] Processing FAILED records");
        List<SyncHeartbeatInboxDevice> batch = deviceHeartBeatSchedulerService.fetchByStatus(ProcessingStatus.FAILED,
                cutoff,
                DEVICE_HEARTBEAT_SYNC, 0L);
        if (batch.isEmpty()) {
            heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] No FAILED records found.");
            return;
        }

        heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] Retrying {} FAILED records", batch.size());

        for (SyncHeartbeatInboxDevice inbox : batch) {
            processInboxRecord(inbox);
        }
        heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] FAILED retry completed.");
    }

    private boolean processInboxRecord(SyncHeartbeatInboxDevice inbox) {
        try (LogContext.Scope s = LogContext.open(LogContext.HEARTBEAT, LogContext.LOCAL_TO_CENTRAL, "HB-S" + inbox.getSyncId())) {
            heartbeatLogger.info("[DeviceHeartBeatSyncScheduler] Processing SyncId={}", inbox.getSyncId());
            SyncHeartbeatOutboxCentral outbox = null;
            try {
                if (!syncPreConditionService.isDestinationReadyForKey(
                        inbox.getPayload().getEncryptionKey(),
                        KeySource.CENTRAL, inbox.getSyncId(),
                        SOURCE_SCHEDULER)) {
                    return false;
                }

                DeviceHeartBeatRequestDTO payload = objectMapper.treeToValue(inbox.getPayload().getPayloadData(),
                        DeviceHeartBeatRequestDTO.class);
                outbox = deviceHeartBeatSchedulerService.createOutboxEntry(inbox, SOURCE_SCHEDULER);

                DeviceHeartBeatCentralRequest request = DeviceHeartBeatCentralRequest.builder()
                        .syncId(inbox.getSyncId())
                        .payload(payload)
                        .build();

                DeviceHeartBeatResponseDTO response = pushToCentralServer(request, outbox);

                deviceHeartBeatSchedulerService.handleCentralResponse(inbox, outbox, response, SOURCE_SCHEDULER);
                return true;
            } catch (CentralServerUnavailableException ex) {
                if (outbox != null) {
                    syncIngestionService.markHeartBeatCentralOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                throw ex;
            } catch (Exception ex) {
                heartbeatLogger.error("[DeviceHeartBeatSyncScheduler] Permanent failure for SyncId={}", inbox.getSyncId(), ex);
                if (outbox != null) {
                    syncIngestionService.markHeartBeatCentralOutboxFailed(outbox.getSyncId(), ex.getMessage());
                }
                deviceHeartBeatSchedulerService.markInboxFailed(inbox.getSyncId(), ex.getMessage());
                return true;
            }

        }
    }

    private DeviceHeartBeatResponseDTO pushToCentralServer(DeviceHeartBeatCentralRequest req,
            SyncHeartbeatOutboxCentral outbox) {
        try {
            ResponseEntity<DeviceHeartBeatResponseDTO> response = signedRestClient.post(
                    deviceHeartBeatUrl,
                    req.getPayload(),
                    DeviceHeartBeatResponseDTO.class,
                    KeySource.CENTRAL,
                    outbox.getPayload().getEncryptionKey().getKeyVersion());
            if (response.getBody() == null) {
                throw new CentralServerUnavailableException("Central server returned null response for SyncId="
                        + req.getSyncId());
            }
            return response.getBody();

        } catch (HttpClientErrorException ex) {
            heartbeatLogger.error("[DeviceHeartBeatSyncScheduler] 4xx error SyncId={} status={} body={}",
                    req.getSyncId(),
                    ex.getStatusCode(),
                    ex.getResponseBodyAsString());

            throw new IllegalStateException("Central rejected request", ex);
        } catch (HttpServerErrorException ex) {
            heartbeatLogger.error("[DeviceHeartBeatSyncScheduler] 5xx error SyncId={}", req.getSyncId(), ex);
            throw new CentralServerUnavailableException("Central server error", ex);
        } catch (ResourceAccessException ex) {

            heartbeatLogger.error("[DeviceHeartBeatSyncScheduler] Unable to reach central server SyncId={}", req.getSyncId(), ex);
            throw new CentralServerUnavailableException("Central server unreachable", ex);
        } catch (CentralServerUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            heartbeatLogger.error("[DeviceHeartBeatSyncScheduler] Unexpected error SyncId={}", req.getSyncId(), ex);
            throw new CentralServerUnavailableException("Unexpected sync error", ex);
        }

    }

}