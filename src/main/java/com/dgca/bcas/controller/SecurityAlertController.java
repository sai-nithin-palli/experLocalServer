package com.dgca.bcas.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.AlertSyncRequestDTO;
import com.dgca.bcas.dto.response.AlertSyncResponseDTO;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.SecurityAlertSyncService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequiredArgsConstructor
public class SecurityAlertController {

    private final SecurityAlertSyncService securityAlertSyncService;

    @PostMapping("/syncDeviceAlerts")
    public ResponseEntity<AlertSyncResponseDTO> syncAlert( @Valid @RequestBody AlertSyncRequestDTO request)
    {
        LogContext.bindRequestId(request.getTransactionId());
        return ResponseEntity.ok( securityAlertSyncService.processSecurityAlertSync(request));
       
    }
}