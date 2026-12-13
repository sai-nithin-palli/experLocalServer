package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;

import com.dgca.bcas.dto.request.UpdateDeviceStatusRequestDTO;
import com.dgca.bcas.dto.response.UpdateDeviceStatusResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class UpdateDeviceStatusService 
{
	private static final Logger deviceStatusLogger = FlowLoggers.deviceStatus(UpdateDeviceStatusService.class);

	private final SyncIngestionService syncIngestionService;
    public UpdateDeviceStatusResponseDTO syncUpdateDeviceStatus(UpdateDeviceStatusRequestDTO request)
    {
    	deviceStatusLogger.info("SyncUpdateDeviceSyncStatus started: requestId={}, vendorId={}",
    	        request.getRequestId(),
    	        request.getVendorId());               
    	
        return syncIngestionService.processUpdateDeviceSyncStatus(request);
    }

}
