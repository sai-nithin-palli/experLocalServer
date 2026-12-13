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
@RequestMapping("/restService/mock-device")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "mock.enabled", havingValue = "true")
public class MockDeviceController {

    private final MockResponseFactory mockResponseFactory;

    @PostMapping("/setBulkAEPData")
    public ResponseEntity<AccessLogCentralSyncResponse> setBulkAEPData(@RequestBody JsonNode body) {
        return mockResponseFactory.deviceReply("setBulkAEPData", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/setDeviceDetails")
    public ResponseEntity<AccessLogCentralSyncResponse> setDeviceDetails(@RequestBody JsonNode body) {
        return mockResponseFactory.deviceReply("setDeviceDetails", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/setEncryptionKey")
    public ResponseEntity<AccessLogCentralSyncResponse> setEncryptionKey(@RequestBody JsonNode body) {
        return mockResponseFactory.deviceReply("setEncryptionKey", body, KeySource.LOCAL_SERVER);
    }

    @PostMapping("/syncAirportDetails")
    public ResponseEntity<AccessLogCentralSyncResponse> syncAirportDetails(@RequestBody JsonNode body) {
        return mockResponseFactory.deviceReply("syncAirportDetails", body, KeySource.LOCAL_SERVER);
    }
}
