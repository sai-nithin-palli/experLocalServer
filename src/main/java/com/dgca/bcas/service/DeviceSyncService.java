package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;

import com.dgca.bcas.dto.request.DeviceRegisterRequestDTO;
import com.dgca.bcas.dto.response.DeviceRegisterResponseDTO;
import com.dgca.bcas.entity.sync.SyncInboxCentral;
import com.dgca.bcas.logging.FlowLoggers;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DeviceSyncService 
{
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(DeviceSyncService.class);

    private final SyncIngestionService syncIngestionService;

    public DeviceRegisterResponseDTO syncDeviceData(DeviceRegisterRequestDTO request) 
    {
    	SyncInboxCentral inboxEntry=null;
    	try
    	{
    		inboxEntry = syncIngestionService.processDeviceSync(request);
    		
    		aepDeviceLogger.info("Device sync completed:");

            return DeviceRegisterResponseDTO.builder()
                    .requestId(request.getRequestId())
                    .status("SUCCESS")
                    .errorCode("")
                    .errorMessage("")
                    .build();

    	} catch (Exception ex)
    	{
            // GlobalExceptionHandler logs and maps the exception; here we only record the failure.
            syncIngestionService.markFailed(inboxEntry, ex.getMessage());
            throw ex;
        }
    }
}
