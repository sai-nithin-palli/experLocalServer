package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;

import com.dgca.bcas.dto.request.AirportSyncRequestDTO;
import com.dgca.bcas.dto.response.AirportSyncResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AirportSyncService {
    private static final Logger aepDeviceLogger = FlowLoggers.aepDevice(AirportSyncService.class);

    private final SyncIngestionService syncIngestionService;

    public AirportSyncResponseDTO syncAirportDetails(AirportSyncRequestDTO request) {
        aepDeviceLogger.info("[AirportSyncService] Came to syncAirportDetails");

        // Any exception is rethrown and mapped by GlobalExceptionHandler; nothing is stored when the save fails.
        syncIngestionService.processAirportDetailsSync(request);
        aepDeviceLogger.info("[AirportSyncService] Airport details stored for requestId={}", request.getRequestId());

        return AirportSyncResponseDTO.builder()
                .requestId(request.getRequestId())
                .status("SUCCESS")
                .errorCode("")
                .errorMessage("")
                .build();
    }
}
