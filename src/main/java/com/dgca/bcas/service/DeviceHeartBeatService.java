package com.dgca.bcas.service;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;

import com.dgca.bcas.dto.request.DeviceHeartBeatRequestDTO;
import com.dgca.bcas.dto.response.DeviceHeartBeatResponseDTO;
import com.dgca.bcas.logging.FlowLoggers;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DeviceHeartBeatService {
    private static final Logger heartbeatLogger = FlowLoggers.heartbeat(DeviceHeartBeatService.class);

    private final SyncIngestionService syncIngestionService;

    public DeviceHeartBeatResponseDTO syncDeviceHeartBeat(
            DeviceHeartBeatRequestDTO request) {

        heartbeatLogger.info("Device heartbeat sync started, vendorId={}",
                request.getVendorId());

        return syncIngestionService.processDeviceHeartBeat(request);
    }
}