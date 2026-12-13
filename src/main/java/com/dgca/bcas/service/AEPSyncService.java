package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.dto.request.BulkAEPSyncRequestDTO;
import com.dgca.bcas.dto.response.BulkAEPSyncResponseDTO;
import com.dgca.bcas.entity.sync.SyncInboxCentral;
import com.dgca.bcas.enums.SyncType;
import com.dgca.bcas.logging.FlowLoggers;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AEPSyncService {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AEPSyncService.class);

    private final SyncIngestionService syncIngestionService;
    
    private static final String AEP_SYNC = "AEP_SYNC";

    // BULK AEP API
    public BulkAEPSyncResponseDTO syncBulkAEPData(BulkAEPSyncRequestDTO request) {
    	 aepDeviceLogger.info("[AEPSyncService] Came to syncBulkAEPData");
    	
    	SyncInboxCentral inboxEntry = null;

        try {
        	inboxEntry = syncIngestionService
        	        .savePayloadAndInbox(request, SyncType.BULK, request.getRequestId(), request.getVendorId(), AEP_SYNC);
	        aepDeviceLogger.info("[AEPSyncService] Completed process processBulkAEP");
        }  catch (Exception ex) {
	       	 markInboxFailure(inboxEntry, "Unexpected Internal Error Occured.");
	         throw ex;         // Re throw so GlobalExceptionHandler returns proper API error response.(if success should be returned remove this )
	         //If processing is done but processed is not updated in that case also failure is returned.
     }
        return BulkAEPSyncResponseDTO.builder()
        		.requestId(request.getRequestId())
                .status("SUCCESS")
                .errorCode(ErrorCodes.REST_API_SUCCESS)
                .errorMessage("")
//                .total(total)
//                .success(successCount)
//                .failed(failedCount)
//                .failures(failures.isEmpty() ? null : failures)
//                .successList(successList)
                .build();
    }
    
    private void markInboxFailure(SyncInboxCentral inboxEntry, String failureReason) {

        if (inboxEntry == null) {
            aepDeviceLogger.error("Inbox entry is null. Failure reason: {}",
                    failureReason);
            return;
        }
        
        try {
            syncIngestionService.markFailed(inboxEntry, failureReason);

        } catch (Exception ex) {
            aepDeviceLogger.error("Failed to update inbox failure status. SyncId: {}",
                    inboxEntry.getSyncId(),
                    ex);
        }
    }
    
}