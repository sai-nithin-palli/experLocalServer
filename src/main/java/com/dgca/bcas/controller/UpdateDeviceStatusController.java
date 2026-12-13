package com.dgca.bcas.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.UpdateDeviceStatusRequestDTO;
import com.dgca.bcas.dto.response.UpdateDeviceStatusResponseDTO;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.UpdateDeviceStatusService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class UpdateDeviceStatusController
{
	 private final UpdateDeviceStatusService updateDeviceStatusService;

	    @PostMapping("/updateAEPDeviceSyncStatus")
	    public ResponseEntity<UpdateDeviceStatusResponseDTO> syncUpdateDeviceStatus(
	            @Valid @RequestBody UpdateDeviceStatusRequestDTO request) 
	    {
	        LogContext.bindRequestId(request.getRequestId());

	        UpdateDeviceStatusResponseDTO result =updateDeviceStatusService.syncUpdateDeviceStatus(request);
	        return ResponseEntity.ok( result);
    }

}
