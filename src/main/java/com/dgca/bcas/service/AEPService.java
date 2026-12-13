package com.dgca.bcas.service;
import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.entity.sync.SyncInboxCentral;
import com.dgca.bcas.entity.sync.SyncOutboxDevice;
import com.dgca.bcas.enums.DeviceSyncStatus;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.SyncInboxCentralRepository;
import com.dgca.bcas.repository.SyncOutboxDeviceRepository;
import com.dgca.bcas.repository.SyncPayloadStoreRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AEPService {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AEPService.class);

    private final SyncOutboxDeviceRepository syncOutboxDeviceRepository;
    private final SyncInboxCentralRepository syncInboxCentralRepository;
    private final SyncPayloadStoreRepository syncPayloadStoreRepository;

    private static final int BATCH_SIZE = 100;

    private static final boolean UNSYNCED_LOGS_STATUS = false;
    private final SyncIngestionService syncIngestionService;
    
    @Transactional(readOnly = true)
    public List<SyncInboxCentral> fetchByStatus(ProcessingStatus status, LocalDateTime cutoff, String entityType, Long afterSyncId) {

        return syncInboxCentralRepository.fetchByStatusAndEntityType(
        		UNSYNCED_LOGS_STATUS,
                status,
                entityType,
                cutoff,
                afterSyncId,
                PageRequest.of(0, BATCH_SIZE)
        );
    }
    
    @Transactional
    public SyncOutboxDevice createOutboxEntry(SyncInboxCentral inbox) {

        return syncOutboxDeviceRepository.save(
                        SyncOutboxDevice.builder()
                                .entityType(inbox.getEntityType())
                                .entityId(inbox.getSyncId())
                                .payload(inbox.getPayload())
                                .syncType(inbox.getSyncType())
                                .status(DeviceSyncStatus.PENDING)
                                .processed(false)

//		                        .iv(inbox.getIv())
                                .build()
                );
    }
    
    @Transactional
    public void handleDeviceResponse(SyncInboxCentral inbox, SyncOutboxDevice outbox,AccessLogCentralSyncResponse response)
    {
    	aepDeviceLogger.info("[AEPService] Came to  handleDeviceResponse Method");
    	if (response != null && response.getStatus() != null
    	        && "SUCCESS".equalsIgnoreCase(response.getStatus().trim())) {
    		
            syncIngestionService.markCentralInboxProcessed(inbox.getSyncId());
            syncIngestionService.markDeviceOutboxSuccess(outbox.getSyncId());

            aepDeviceLogger.info("[AEPService] Successfully synced SyncId={}", inbox.getSyncId());
            return;
        }
    	String errorMessage =response != null ? response.getErrorMessage(): "Null response received from device";
        syncIngestionService.markCentralInboxFailed(inbox.getSyncId(), errorMessage);
        syncIngestionService.markDeviceOutboxFailed(outbox.getSyncId(), errorMessage);

        aepDeviceLogger.warn("[AEPService] Device returned FAILED for SyncId={} | Error={}",
                inbox.getSyncId(), errorMessage);
    }

    // Retention cleanup: deletes one batch of outbox rows older than the cutoff. Returns 0 when nothing is left.
    @Transactional
    public int deleteOutboxBatch(LocalDateTime cutoff, int batchSize) {
        List<Long> outboxIds = syncOutboxDeviceRepository.findSyncIdsCreatedBefore(cutoff, PageRequest.of(0, batchSize));
        if (outboxIds.isEmpty()) {
            return 0;
        }
        return syncOutboxDeviceRepository.deleteBySyncIds(outboxIds);
    }

    // Retention cleanup: deletes one batch of synced inbox rows older than the cutoff.
    // Order matters because of the foreign keys: outbox rows first, then inbox rows, then the payload rows.
    @Transactional
    public int deleteSyncedInboxBatch(LocalDateTime cutoff, int batchSize) {
        List<Long> inboxIds = syncInboxCentralRepository.findSyncedSyncIdsReceivedBefore(cutoff, PageRequest.of(0, batchSize));
        if (inboxIds.isEmpty()) {
            return 0;
        }

        List<Long> payloadIds = syncInboxCentralRepository.findPayloadIdsBySyncIds(inboxIds);

        if (!payloadIds.isEmpty()) {
            syncOutboxDeviceRepository.deleteByPayloadIds(payloadIds);
        }

        int inboxDeleted = syncInboxCentralRepository.deleteBySyncIds(inboxIds);

        if (!payloadIds.isEmpty()) {
            syncPayloadStoreRepository.deleteUnreferencedByPayloadIds(payloadIds);
        }

        aepDeviceLogger.debug("Cleanup batch deleted {} synced inbox row(s)", inboxDeleted);
        return inboxDeleted;
    }
}
