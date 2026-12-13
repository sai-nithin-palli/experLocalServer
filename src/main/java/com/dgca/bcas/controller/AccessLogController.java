package com.dgca.bcas.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.AccessLogDTO;
import com.dgca.bcas.dto.response.AccessLogSyncResponseDTO;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.AccessLogSyncService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class AccessLogController 
{
    private final AccessLogSyncService accessLogSyncService;

    @PostMapping("/syncDeviceAccessLogs")
    public ResponseEntity<AccessLogSyncResponseDTO> syncAccessLog(
            @Valid @RequestBody AccessLogDTO request) 
    {
        LogContext.bindRequestId(request.getRequestId());

        AccessLogSyncResponseDTO result =accessLogSyncService.syncAccessLogData(request);
        return ResponseEntity.ok( result);
    }
}