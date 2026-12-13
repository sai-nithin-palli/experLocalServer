package com.dgca.bcas.controller;

import org.slf4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.BulkAEPSyncRequestDTO;
import com.dgca.bcas.dto.response.BulkAEPSyncResponseDTO;
import com.dgca.bcas.exception.BadRequestException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.AEPSyncService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class AEPSyncController {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AEPSyncController.class);

    private final AEPSyncService aepSyncService;

    @PostMapping("/setBulkAEPData")
    public ResponseEntity<BulkAEPSyncResponseDTO> syncBulkAEPData(
            @Valid @RequestBody BulkAEPSyncRequestDTO request) {
    	LogContext.bindRequestId(request.getRequestId());

    	   try {
    		   aepDeviceLogger.info("[AEPSyncController] Going to syncBulkAEP Data");
    	        BulkAEPSyncResponseDTO response = aepSyncService.syncBulkAEPData(request);
    	        return ResponseEntity.ok(response);

    	    } catch (BadRequestException ex) {
    	        BulkAEPSyncResponseDTO response = BulkAEPSyncResponseDTO.builder()
    	                .requestId(request.getRequestId())
    	                .status("FAILURE")
    	                .errorCode(ex.getErrorCode())
    	                .errorMessage("The request contains invalid or unsupported data.")
    	                .build();

    	        return ResponseEntity
    	                .status(HttpStatus.BAD_REQUEST)
    	                .body(response);
    	    }


    }
    
    
}