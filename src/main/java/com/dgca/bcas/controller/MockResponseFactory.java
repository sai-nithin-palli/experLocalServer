package com.dgca.bcas.controller;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.Base64;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import com.dgca.bcas.constants.ErrorCodes;
import com.dgca.bcas.constants.SecurityConstants;
import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.security.KeyManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;

import jakarta.servlet.http.HttpServletRequest;

@Component
@ConditionalOnProperty(name = "mock.enabled", havingValue = "true")
public class MockResponseFactory {
    private static Logger flowLog() {
        return FlowLoggers.current(MockResponseFactory.class);
    }

    private static final String MODE_SUCCESS = "SUCCESS";
    private static final String MODE_FAILED = "FAILED";
    private static final String MODE_BAD_REQUEST = "400";
    private static final String STATUS_FAILURE = "FAILURE";
    private static final String MOCK_PREFIX = "Mock ";

    private final HttpServletRequest httpServletRequest;
    private final KeyManagementService keyManagementService;
    private final ObjectWriter canonicalJsonWriter;

    // Explicit constructor: Lombok does not copy @Qualifier onto generated constructor params.
    public MockResponseFactory(
            HttpServletRequest httpServletRequest,
            KeyManagementService keyManagementService,
            @Qualifier("canonicalJsonWriter") ObjectWriter canonicalJsonWriter) {

        this.httpServletRequest = httpServletRequest;
        this.keyManagementService = keyManagementService;
        this.canonicalJsonWriter = canonicalJsonWriter;
    }

    @Value("${mock.central.mode:SUCCESS}")
    private String centralMode;

    @Value("${mock.device.mode:SUCCESS}")
    private String deviceMode;

    public ResponseEntity<AccessLogCentralSyncResponse> centralReply(
            String endpoint, JsonNode body, KeySource expectedSigner) {
        return reply("mock-central/" + endpoint, body, expectedSigner, centralMode);
    }

    public ResponseEntity<AccessLogCentralSyncResponse> deviceReply(
            String endpoint, JsonNode body, KeySource expectedSigner) {
        return reply("mock-device/" + endpoint, body, expectedSigner, deviceMode);
    }

    private ResponseEntity<AccessLogCentralSyncResponse> reply(
            String endpoint, JsonNode body, KeySource expectedSigner, String mode) {

        String requestId = body != null && body.hasNonNull("requestId")
                ? body.get("requestId").asText()
                : null;

        String signatureValid = verifySignature(body, expectedSigner);
        flowLog().info("[MOCK {}] requestId={} mode={} signatureValid={}",
                endpoint, requestId, mode, signatureValid);
        
        // G-05: Log only metadata, not full payload (may contain sensitive data).
        flowLog().debug("[MOCK {}] payloadFields={}", endpoint,
                body != null ? body.size() : 0);

        return switch (mode == null ? MODE_SUCCESS : mode.trim().toUpperCase()) {

            case MODE_FAILED -> ResponseEntity.ok(
                    response(requestId, STATUS_FAILURE, ErrorCodes.INTERNAL_PROCESSING_ERROR,
                            MOCK_PREFIX + endpoint + " validation failure"));

            case MODE_BAD_REQUEST -> ResponseEntity.badRequest().body(
                    response(requestId, STATUS_FAILURE, ErrorCodes.BAD_REQUEST,
                            MOCK_PREFIX + endpoint + " rejected the request"));

            case "500" -> ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                    response(requestId, STATUS_FAILURE, ErrorCodes.INTERNAL_PROCESSING_ERROR,
                            MOCK_PREFIX + endpoint + " is unavailable"));

            default -> ResponseEntity.ok(
                    response(requestId, MODE_SUCCESS, ErrorCodes.REST_API_SUCCESS, ""));
        };
    }

    private AccessLogCentralSyncResponse response(
            String requestId, String status, String errorCode, String errorMessage) {

        return AccessLogCentralSyncResponse.builder()
                .requestId(requestId)
                .status(status)
                .errorCode(errorCode)
                .errorMessage(errorMessage)
                .build();
    }

    private String verifySignature(JsonNode body, KeySource expectedSigner) {

        String signature = httpServletRequest.getHeader(SecurityConstants.HEADER_SIGNATURE);
        String keyVersion = httpServletRequest.getHeader(SecurityConstants.HEADER_KEY_VERSION);

        if (signature == null || keyVersion == null) {
            return "NO_SIGNATURE_HEADERS";
        }

        try {
            Signature verifier = Signature.getInstance(SecurityConstants.SIGNATURE_ALGORITHM);
            verifier.initVerify(keyManagementService.getVerificationPublicKey(
                    expectedSigner, null, keyVersion));
            verifier.update(canonicalJsonWriter.writeValueAsString(body)
                    .getBytes(StandardCharsets.UTF_8));

            return String.valueOf(verifier.verify(Base64.getDecoder().decode(signature)));

        } catch (Exception ex) {
            // Most often the LOCAL_SERVER PUBLIC key has not been seeded via /addKey yet.
            return "UNVERIFIABLE (" + ex.getClass().getSimpleName() + ")";
        }
    }
}
