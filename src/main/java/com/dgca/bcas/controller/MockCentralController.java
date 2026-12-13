package com.dgca.bcas.controller;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.enums.KeySource;
import com.fasterxml.jackson.databind.JsonNode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("/restService/mock-central")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "mock.enabled", havingValue = "true")
public class MockCentralController {

    private final MockResponseFactory mockResponseFactory;

    @PostMapping("/access-logs")
    public ResponseEntity<AccessLogCentralSyncResponse> accessLogs(@RequestBody JsonNode body) {
        return mockResponseFactory.centralReply("access-logs", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/security-logs")
    public ResponseEntity<AccessLogCentralSyncResponse> securityLogs(@RequestBody JsonNode body) {
        return mockResponseFactory.centralReply("security-logs", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/device-heartbeat")
    public ResponseEntity<AccessLogCentralSyncResponse> deviceHeartbeat(@RequestBody JsonNode body) {
        return mockResponseFactory.centralReply("device-heartbeat", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/device-key-sync")
    public ResponseEntity<AccessLogCentralSyncResponse> deviceKeySync(@RequestBody JsonNode body) {
        return mockResponseFactory.centralReply("device-key-sync", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/update-device-status")
    public ResponseEntity<AccessLogCentralSyncResponse> updateDeviceStatus(@RequestBody JsonNode body) {
        return mockResponseFactory.centralReply("update-device-status", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/set-encryption-key")
    public ResponseEntity<AccessLogCentralSyncResponse> setEncryptionKey(@RequestBody JsonNode body) {
        return mockResponseFactory.centralReply("set-encryption-key", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/terminal-heartbeat")
    public ResponseEntity<AccessLogCentralSyncResponse> terminalHeartBeat(@RequestBody JsonNode body) {
        return mockResponseFactory.centralReply("terminal-heartbeat", body, KeySource.LOCAL_SERVER);
    }
}
