package com.dgca.bcas.service;
import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.entity.sync.SyncAccessInboxDevice;
import com.dgca.bcas.entity.sync.SyncAccessOutboxCentral;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.enums.SyncStatus;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.SyncAccessInboxDeviceRepository;
import com.dgca.bcas.repository.SyncAccessOutboxCentralRepository;
import com.dgca.bcas.repository.SyncAccessPayloadStoreRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AccessLogService
{
    private static final Logger accessLogLogger = FlowLoggers.accessLog(AccessLogService.class);

    private final SyncAccessOutboxCentralRepository syncAccessOutboxCentralRepository;
    private final SyncAccessInboxDeviceRepository syncAccessInboxDeviceRepository;
    private final SyncAccessPayloadStoreRepository syncAccessPayloadStoreRepository;

    private static final int BATCH_SIZE = 100;

    private static final boolean UNSYNCED_LOGS_STATUS = false;
    private final SyncIngestionService syncIngestionService;
    
    @Transactional(readOnly = true)
    public List<SyncAccessInboxDevice> fetchByStatus(ProcessingStatus status, LocalDateTime cutoff, String entityType, Long afterSyncId) {

        return syncAccessInboxDeviceRepository.fetchByStatusAndEntityType(
        		UNSYNCED_LOGS_STATUS,
                status,
                entityType,
                cutoff,
                afterSyncId,
                PageRequest.of(0, BATCH_SIZE)
        );
    }
    
    @Transactional
    public SyncAccessOutboxCentral createOutboxEntry( SyncAccessInboxDevice inbox, String sourceScheduler) {
    	accessLogLogger.info("[{}] Going to create createOutboxEntry for SyncId={}", sourceScheduler, inbox.getSyncId());

    	SyncAccessOutboxCentral outbox = SyncAccessOutboxCentral.builder()
				                        .entityType(inbox.getEntityType())
				                        .entityId(inbox.getSyncId())
				                        .payload(inbox.getPayload())
				                        .syncType(inbox.getSyncType())
				                        .status(SyncStatus.PENDING)
				                        .processed(false)

//				                        .iv(inbox.getIv())
				                        .build();

        return syncAccessOutboxCentralRepository.save(outbox);
    }
    
    @Transactional
    public void handleCentralResponse(SyncAccessInboxDevice inbox, SyncAccessOutboxCentral outbox,
                                      AccessLogCentralSyncResponse response, String sourceScheduler) {
    	accessLogLogger.info("[{}] Came to  handleCentralResponse Method", sourceScheduler);
        if ("SUCCESS".equalsIgnoreCase(response.getStatus())) {

        	syncIngestionService.markAccessDeviceInboxProcessed(inbox.getSyncId());
        	syncIngestionService.markAccessCentralOutboxSuccess(outbox.getSyncId());  
            
            accessLogLogger.info("[{}] Successfully synced SyncId={}",sourceScheduler, inbox.getSyncId());
            return;
        }

        // Central server returned a FAILED status in the response body (not an HTTP error)
        // Treat as permanent — mark both inbox and outbox FAILED
        String errorMessage = response.getErrorMessage();

        syncIngestionService.markAccessDeviceInboxFailed(inbox.getSyncId(), errorMessage);
        syncIngestionService.markAccessCentralOutboxFailed(outbox.getSyncId(), errorMessage);

        accessLogLogger.warn("[{}] Central returned FAILED for SyncId={} | Error={}",
        		sourceScheduler, inbox.getSyncId(), errorMessage);
    }
    
    public void markInboxFailed(Long syncId, String errorMessage) {
        syncIngestionService.markAccessDeviceInboxFailed(syncId, errorMessage);
    }

    // Retention cleanup: deletes one batch of outbox rows older than the cutoff. Returns 0 when nothing is left.
    @Transactional
    public int deleteOutboxBatch(LocalDateTime cutoff, int batchSize) {
        List<Long> outboxIds = syncAccessOutboxCentralRepository.findSyncIdsCreatedBefore(cutoff, PageRequest.of(0, batchSize));
        if (outboxIds.isEmpty()) {
            return 0;
        }
        return syncAccessOutboxCentralRepository.deleteBySyncIds(outboxIds);
    }

    // Retention cleanup: deletes one batch of synced inbox rows older than the cutoff.
    // Order matters because of the foreign keys: outbox rows first, then inbox rows, then the payload rows.
    @Transactional
    public int deleteSyncedInboxBatch(LocalDateTime cutoff, int batchSize) {
        List<Long> inboxIds = syncAccessInboxDeviceRepository.findSyncedSyncIdsReceivedBefore(cutoff, PageRequest.of(0, batchSize));
        if (inboxIds.isEmpty()) {
            return 0;
        }

        List<Long> payloadIds = syncAccessInboxDeviceRepository.findPayloadIdsBySyncIds(inboxIds);

        if (!payloadIds.isEmpty()) {
            syncAccessOutboxCentralRepository.deleteByPayloadIds(payloadIds);
        }

        int inboxDeleted = syncAccessInboxDeviceRepository.deleteBySyncIds(inboxIds);

        if (!payloadIds.isEmpty()) {
            syncAccessPayloadStoreRepository.deleteUnreferencedByPayloadIds(payloadIds);
        }

        accessLogLogger.debug("Cleanup batch deleted {} synced inbox row(s)", inboxDeleted);
        return inboxDeleted;
    }
}
