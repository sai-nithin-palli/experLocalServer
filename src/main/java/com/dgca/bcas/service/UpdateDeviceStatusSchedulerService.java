package com.dgca.bcas.service;

import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.dto.response.UpdateDeviceStatusResponseDTO;
import com.dgca.bcas.entity.sync.SyncInboxDevice;
import com.dgca.bcas.entity.sync.SyncOutboxCentral;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.enums.SyncStatus;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.SyncInboxDeviceRepository;
import com.dgca.bcas.repository.SyncOutboxCentralRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class UpdateDeviceStatusSchedulerService 
{
    private static final Logger deviceStatusLogger = FlowLoggers.deviceStatus(UpdateDeviceStatusSchedulerService.class);

    private static final int BATCH_SIZE = 100;
    private static final boolean UNSYNCED_STATUS = false;

    private final SyncInboxDeviceRepository syncInboxDeviceRepository;
    private final SyncOutboxCentralRepository syncOutboxCentralRepository;
    private final SyncIngestionService syncIngestionService;

    @Transactional(readOnly = true)
    public List<SyncInboxDevice> fetchByStatus(
            ProcessingStatus status,
            LocalDateTime cutoff,
            String entityType,
            Long afterSyncId) {

        return syncInboxDeviceRepository.fetchByStatusAndEntityType(
                UNSYNCED_STATUS,
                status,
                entityType,
                cutoff,
                afterSyncId,
                PageRequest.of(0, BATCH_SIZE));
    }

    @Transactional
    public SyncOutboxCentral createOutboxEntry(
            SyncInboxDevice inbox,
            String sourceScheduler) {

        deviceStatusLogger.info("[{}] Creating Central Outbox entry for SyncId={}",
                sourceScheduler,
                inbox.getSyncId());

        SyncOutboxCentral outbox = SyncOutboxCentral.builder()
                .entityType(inbox.getEntityType())
                .entityId(inbox.getSyncId())
                .payload(inbox.getPayload())
                .syncType(inbox.getSyncType())
                .status(SyncStatus.PENDING)
                .processed(false)

//                .iv(inbox.getIv())
                .build();

        return syncOutboxCentralRepository.save(outbox);
    }

    @Transactional
    public void handleCentralResponse(
            SyncInboxDevice inbox,
            SyncOutboxCentral outbox,
            UpdateDeviceStatusResponseDTO response,
            String sourceScheduler) {

        deviceStatusLogger.info("[{}] Handling Central response for SyncId={}",
                sourceScheduler,
                inbox.getSyncId());

        if ("SUCCESS".equalsIgnoreCase(response.getStatus())) {

            syncIngestionService.markDeviceInboxProcessed(inbox.getSyncId());
            syncIngestionService.markCentralOutboxSuccess(outbox.getSyncId());

            deviceStatusLogger.info("[{}] Successfully synced SyncId={}",
                    sourceScheduler,
                    inbox.getSyncId());

            return;
        }

        String errorMessage = response.getErrorMessage();

        syncIngestionService.markDeviceInboxFailed(
                inbox.getSyncId(),
                errorMessage);

        syncIngestionService.markCentralOutboxFailed(
                outbox.getSyncId(),
                errorMessage);

        deviceStatusLogger.warn("[{}] Central returned FAILED for SyncId={} | Error={}",
                sourceScheduler,
                inbox.getSyncId(),
                errorMessage);
    }

    @Transactional
    public void markInboxFailed(
            Long syncId,
            String errorMessage) {

        deviceStatusLogger.error("Marking Inbox record FAILED. SyncId={}, Error={}",
                syncId,
                errorMessage);

        syncIngestionService.markDeviceInboxFailed(
                syncId,
                errorMessage);
    }

}