package com.dgca.bcas.service;

import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.dto.response.DeviceHeartBeatResponseDTO;
import com.dgca.bcas.entity.sync.SyncHeartbeatInboxDevice;
import com.dgca.bcas.entity.sync.SyncHeartbeatOutboxCentral;
import com.dgca.bcas.entity.sync.SyncInboxDevice;
import com.dgca.bcas.entity.sync.SyncOutboxCentral;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.enums.SyncStatus;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.SyncHeartbeatInboxDeviceRepository;
import com.dgca.bcas.repository.SyncHeartbeatOutboxCentralRepository;
import com.dgca.bcas.repository.SyncHeartbeatPayloadStoreRepository;
import com.dgca.bcas.repository.SyncInboxDeviceRepository;
import com.dgca.bcas.repository.SyncOutboxCentralRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DeviceHeartBeatSchedulerService 
{
    private static final Logger heartbeatLogger = FlowLoggers.heartbeat(DeviceHeartBeatSchedulerService.class);

    private static final int BATCH_SIZE = 100;
    private static final boolean UNSYNCED_STATUS = false;

    private final SyncHeartbeatInboxDeviceRepository syncHeartbeatInboxDeviceRepository;
    private final SyncHeartbeatOutboxCentralRepository syncHeartbeatOutboxCentralRepository;
    private final SyncHeartbeatPayloadStoreRepository syncHeartbeatPayloadStoreRepository;
    private final SyncIngestionService syncIngestionService;

  
    @Transactional(readOnly = true)
    public List<SyncHeartbeatInboxDevice> fetchByStatus(ProcessingStatus status, LocalDateTime cutoff, String entityType, Long afterSyncId)
    {
        return syncHeartbeatInboxDeviceRepository.fetchByStatusAndEntityType(
                UNSYNCED_STATUS,
                status,
                entityType,
                cutoff,
                afterSyncId,
                PageRequest.of(0, BATCH_SIZE));
    }

    @Transactional
    public SyncHeartbeatOutboxCentral createOutboxEntry( SyncHeartbeatInboxDevice inbox,String sourceScheduler)
    {
        heartbeatLogger.info("[{}] Creating Central Outbox entry for SyncId={}", sourceScheduler,inbox.getSyncId());

        SyncHeartbeatOutboxCentral outbox = SyncHeartbeatOutboxCentral.builder()
                .entityType(inbox.getEntityType())
                .entityId(inbox.getSyncId())
                .payload(inbox.getPayload())
                .syncType(inbox.getSyncType())
                .status(SyncStatus.PENDING)
                .processed(false)

//                .iv(inbox.getIv())
                .build();

        return syncHeartbeatOutboxCentralRepository.save(outbox);
    }

    @Transactional
    public void handleCentralResponse( SyncHeartbeatInboxDevice inbox,SyncHeartbeatOutboxCentral outbox,
    		DeviceHeartBeatResponseDTO response, String sourceScheduler) 
    {
        heartbeatLogger.info("[{}] Handling Central response for SyncId={}", sourceScheduler,inbox.getSyncId());
        if ("SUCCESS".equalsIgnoreCase(response.getStatus())) 
        {
            syncIngestionService.markHeartBeatDeviceInboxProcessed( inbox.getSyncId());
            syncIngestionService.markHeartBeatCentralOutboxSuccess( outbox.getSyncId());
            heartbeatLogger.info("[{}] Successfully synced SyncId={}",sourceScheduler, inbox.getSyncId());
            return;
        }

        String errorMessage = response.getErrorMessage();
        syncIngestionService.markHeartBeatDeviceInboxFailed( inbox.getSyncId(),errorMessage);
        syncIngestionService.markHeartBeatCentralOutboxFailed( outbox.getSyncId(), errorMessage);

        heartbeatLogger.warn("[{}] Central returned FAILED for SyncId={} Error={}",  sourceScheduler, inbox.getSyncId(), errorMessage);
    }

    @Transactional
    public void markInboxFailed(Long syncId,String errorMessage) 
    {
        syncIngestionService.markHeartBeatDeviceInboxFailed(syncId, errorMessage);
    }

    // Retention cleanup: deletes one batch of outbox rows older than the cutoff. Returns 0 when nothing is left.
    @Transactional
    public int deleteOutboxBatch(LocalDateTime cutoff, int batchSize) {
        List<Long> outboxIds = syncHeartbeatOutboxCentralRepository.findSyncIdsCreatedBefore(cutoff, PageRequest.of(0, batchSize));
        if (outboxIds.isEmpty()) {
            return 0;
        }
        return syncHeartbeatOutboxCentralRepository.deleteBySyncIds(outboxIds);
    }

    // Retention cleanup: deletes one batch of synced inbox rows older than the cutoff.
    // Order matters because of the foreign keys: outbox rows first, then inbox rows, then the payload rows.
    @Transactional
    public int deleteSyncedInboxBatch(LocalDateTime cutoff, int batchSize) {
        List<Long> inboxIds = syncHeartbeatInboxDeviceRepository.findSyncedSyncIdsReceivedBefore(cutoff, PageRequest.of(0, batchSize));
        if (inboxIds.isEmpty()) {
            return 0;
        }

        List<Long> payloadIds = syncHeartbeatInboxDeviceRepository.findPayloadIdsBySyncIds(inboxIds);

        if (!payloadIds.isEmpty()) {
            syncHeartbeatOutboxCentralRepository.deleteByPayloadIds(payloadIds);
        }

        int inboxDeleted = syncHeartbeatInboxDeviceRepository.deleteBySyncIds(inboxIds);

        if (!payloadIds.isEmpty()) {
            syncHeartbeatPayloadStoreRepository.deleteUnreferencedByPayloadIds(payloadIds);
        }

        heartbeatLogger.debug("Cleanup batch deleted {} synced inbox row(s)", inboxDeleted);
        return inboxDeleted;
    }
}
