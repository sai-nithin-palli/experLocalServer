package com.dgca.bcas.controller;

import org.slf4j.Logger;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.AirportSyncRequestDTO;
import com.dgca.bcas.dto.response.AirportSyncResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.service.AirportSyncService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class AirportSyncController {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AirportSyncController.class);

    private final AirportSyncService airportSyncService;

    @PostMapping("/syncAirportDetails")
    public ResponseEntity<AirportSyncResponseDTO> syncAirportDetails(
            @Valid @RequestBody AirportSyncRequestDTO request) {
        LogContext.bindRequestId(request.getRequestId());
        aepDeviceLogger.info("[AirportSyncController] Came to syncAirportDetails API");

        AirportSyncResponseDTO response = airportSyncService.syncAirportDetails(request);
        return ResponseEntity.ok(response);
    }
}
