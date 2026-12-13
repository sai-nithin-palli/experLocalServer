package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;

import com.dgca.bcas.dto.request.AccessLogDTO;
import com.dgca.bcas.dto.response.AccessLogSyncResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AccessLogSyncService 
{
    private static final Logger accessLogLogger = FlowLoggers.accessLog(AccessLogSyncService.class);

    private final SyncIngestionService syncIngestionService;
    public AccessLogSyncResponseDTO syncAccessLogData(AccessLogDTO request)
    {
    	accessLogLogger.info("Came to Access Log Controller");

        return syncIngestionService.processAccessLogSync(request);
    }
}