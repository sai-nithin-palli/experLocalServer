package com.dgca.bcas.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.SetDeviceKeySyncStatusRequestDTO;
import com.dgca.bcas.dto.response.SetDeviceKeySyncStatusResponseDTO;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.SetDeviceKeySyncStatusService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequiredArgsConstructor
public class SetDeviceKeySyncStatusController {

    private final SetDeviceKeySyncStatusService setDeviceKeySyncStatusService;

    @PostMapping("/setDeviceKeySyncStatus")
    public ResponseEntity<SetDeviceKeySyncStatusResponseDTO> setDeviceKeySyncStatus(
            @Valid @RequestBody SetDeviceKeySyncStatusRequestDTO request) 
    {
        LogContext.bindRequestId(request.getRequestId());
        SetDeviceKeySyncStatusResponseDTO response = setDeviceKeySyncStatusService.setDeviceKeySyncStatus(request);

        return ResponseEntity.ok(response);
    }
}