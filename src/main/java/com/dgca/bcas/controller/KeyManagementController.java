package com.dgca.bcas.controller;

import org.slf4j.Logger;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;

import org.springframework.web.bind.annotation.RequestBody;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.KeyManagementRequestDTO;
import com.dgca.bcas.dto.request.SetEncryptionKeyRequestDTO;
import com.dgca.bcas.dto.response.ApiResponseDTO;
import com.dgca.bcas.dto.response.SetEncryptionKeyResponseDTO;

import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.KeyManagementAdminService;
import com.dgca.bcas.service.SetEncryptionKeyService;


import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class KeyManagementController {
    private static final Logger keySyncLogger = FlowLoggers.keySync(KeyManagementController.class);

    private final KeyManagementAdminService keyManagementAdminService;

    private final SetEncryptionKeyService setEncryptionKeyService;
    
    @PostMapping("/addKey")
    public ResponseEntity<ApiResponseDTO<Void>> addKey(@Valid @RequestBody KeyManagementRequestDTO request) {
        keyManagementAdminService.saveKey(request);
        return ResponseEntity.ok(ApiResponseDTO.success());
    }
    
    @PostMapping("/setEncryptionKey")
    public ResponseEntity<SetEncryptionKeyResponseDTO> setEncryptionKey(
            @Valid @RequestBody SetEncryptionKeyRequestDTO request) 
    {
    	LogContext.bindRequestId(request.getRequestId());
    	keySyncLogger.info("Received setEncryptionKey request: requestId={}", request.getRequestId());

        SetEncryptionKeyResponseDTO response = setEncryptionKeyService.process(request);

        return ResponseEntity.ok(response);
    }
}