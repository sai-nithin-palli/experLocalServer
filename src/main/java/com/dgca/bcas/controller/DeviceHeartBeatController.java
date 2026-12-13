package com.dgca.bcas.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.request.DeviceHeartBeatRequestDTO;
import com.dgca.bcas.dto.response.DeviceHeartBeatResponseDTO;
import com.dgca.bcas.service.DeviceHeartBeatService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequiredArgsConstructor
public class DeviceHeartBeatController {

    private final DeviceHeartBeatService deviceHeartBeatService;

    @PostMapping("/syncDeviceHeartBeat")
    public ResponseEntity<DeviceHeartBeatResponseDTO> syncDeviceHeartBeat(
            @Valid @RequestBody DeviceHeartBeatRequestDTO request) {

        DeviceHeartBeatResponseDTO response =
                deviceHeartBeatService.syncDeviceHeartBeat(request);

        return ResponseEntity.ok(response);
    }
}