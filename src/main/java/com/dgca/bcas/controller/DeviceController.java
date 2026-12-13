package com.dgca.bcas.controller;

import org.slf4j.Logger;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.DeviceRegisterRequestDTO;
import com.dgca.bcas.dto.response.DeviceRegisterResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.DeviceSyncService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class DeviceController 
{
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(DeviceController.class);

    private final DeviceSyncService deviceSyncService;

    @PostMapping(value = "/setDeviceDetails")
    public ResponseEntity<DeviceRegisterResponseDTO> registerDevice(@Valid
    		@RequestBody DeviceRegisterRequestDTO request)
    {
    	LogContext.bindRequestId(request.getRequestId());
    	aepDeviceLogger.info("Came to Register Device API");
        
        DeviceRegisterResponseDTO response =deviceSyncService.syncDeviceData(request);
        return ResponseEntity.ok(response);
    }
}