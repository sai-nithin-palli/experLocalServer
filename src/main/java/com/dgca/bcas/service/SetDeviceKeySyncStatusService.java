package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;

import com.dgca.bcas.dto.request.SetDeviceKeySyncStatusRequestDTO;
import com.dgca.bcas.dto.response.SetDeviceKeySyncStatusResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class SetDeviceKeySyncStatusService {
    private static final Logger keySyncLogger = FlowLoggers.keySync(SetDeviceKeySyncStatusService.class);

    private final SyncIngestionService syncIngestionService;

    public SetDeviceKeySyncStatusResponseDTO setDeviceKeySyncStatus(
            SetDeviceKeySyncStatusRequestDTO request) {

        keySyncLogger.info("SetDeviceKeySyncStatus started. requestId={}, vendorId={}",
                request.getRequestId(),
                request.getVendorId());

        return syncIngestionService.processSetDeviceKeySyncStatus(request);
    }
}