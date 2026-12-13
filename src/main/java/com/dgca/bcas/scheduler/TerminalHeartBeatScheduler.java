package com.dgca.bcas.scheduler;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import com.dgca.bcas.config.CentralServerHeaderProperties;
import com.dgca.bcas.dto.request.TerminalHeartBeatDtlsVo;
import com.dgca.bcas.dto.request.TerminalHeartBeatRequestDTO;
import com.dgca.bcas.dto.response.AccessLogCentralSyncResponse;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.exception.KeyNotProvisionedException;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.AesEncryptionService;
import com.dgca.bcas.security.KeyCipherService;
import com.dgca.bcas.security.KeyStoreManager;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.service.KeySyncPushService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/**
 * Sends the local server's terminal heartbeat to Central on a fixed delay.
 * The details are encrypted with the latest CENTRAL SECRET key and the request is signed
 * by SignedRestClient with the local private key whose public half is synced to Central.
 * Fire-and-forget: a missed heartbeat is simply replaced by the next tick.
 */
@Component
@RequiredArgsConstructor
public class TerminalHeartBeatScheduler {
    private static final Logger heartbeatLogger = FlowLoggers.heartbeat(TerminalHeartBeatScheduler.class);

    private static final String SUCCESS = "SUCCESS";
    private static final DateTimeFormatter SERVER_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final KeySyncPushService keySyncPushService;
    private final KeyStoreManager keyStoreManager;
    private final KeyCipherService keyCipherService;
    private final AesEncryptionService aesEncryptionService;
    private final SignedRestClient signedRestClient;
    private final CentralServerHeaderProperties centralServerHeaderProperties;
    private final ObjectMapper objectMapper;

    @Value("${central.server.terminal-heartbeat.url}")
    private String terminalHeartBeatUrl;

    @Scheduled(fixedDelayString = "${terminal.heartbeat.sync.delay}")
    public void sendTerminalHeartBeat() {
        try (LogContext.Scope s = LogContext.open(LogContext.HEARTBEAT, LogContext.LOCAL_TO_CENTRAL, LogContext.newId("THB-RUN"))) {
            heartbeatLogger.info("[TerminalHeartBeatScheduler] Triggered");

            try {
                // Latest CENTRAL SECRET held locally; it came from Central, so Central already has it.
                KeyManagement centralSecret = keySyncPushService.resolveTransportSecret(KeySource.CENTRAL, null);

                TerminalHeartBeatDtlsVo details = TerminalHeartBeatDtlsVo.builder()
                        .terminalCode(centralServerHeaderProperties.getTerminalCode())
                        .airportCode(centralServerHeaderProperties.getAirportCode())
                        .serverTime(LocalDateTime.now(ZoneId.systemDefault()).format(SERVER_TIME_FORMAT))
                        .build();

                TerminalHeartBeatRequestDTO request = TerminalHeartBeatRequestDTO.builder()
                        .terminalHeartBeatDtlsVo(aesEncryptionService.encryptWithKey(
                                objectMapper.writeValueAsString(details), rawKeyMaterial(centralSecret)))
                        .build();

                heartbeatLogger.info("[TerminalHeartBeatScheduler] Sending terminalCode={} airportCode={} serverTime={} secretKeyVersion={}",
                        details.getTerminalCode(), details.getAirportCode(), details.getServerTime(),
                        centralSecret.getKeyVersion());

                ResponseEntity<AccessLogCentralSyncResponse> response = signedRestClient.post(
                        terminalHeartBeatUrl,
                        request,
                        AccessLogCentralSyncResponse.class,
                        KeySource.CENTRAL,
                        centralSecret.getKeyVersion());

                AccessLogCentralSyncResponse body = response.getBody();
                if (body != null && SUCCESS.equalsIgnoreCase(body.getStatus())) {
                    heartbeatLogger.info("[TerminalHeartBeatScheduler] Terminal heartbeat accepted by Central");
                } else {
                    heartbeatLogger.warn("[TerminalHeartBeatScheduler] Central did not accept the terminal heartbeat. errorCode={} errorMessage={}",
                            body != null ? body.getErrorCode() : null,
                            body != null ? body.getErrorMessage() : "empty response");
                }

            } catch (KeyNotProvisionedException ex) {
                heartbeatLogger.warn("[TerminalHeartBeatScheduler] Heartbeat skipped, no CENTRAL SECRET key provisioned yet: {}",
                        ex.getMessage());
            } catch (HttpClientErrorException ex) {
                heartbeatLogger.error("[TerminalHeartBeatScheduler] Central rejected the terminal heartbeat (4xx) status={} body={}",
                        ex.getStatusCode(), ex.getResponseBodyAsString());
            } catch (HttpServerErrorException | ResourceAccessException ex) {
                heartbeatLogger.warn("[TerminalHeartBeatScheduler] Central server unavailable, will retry next tick: {}",
                        ex.getMessage());
            } catch (Exception ex) {
                heartbeatLogger.error("[TerminalHeartBeatScheduler] Unexpected error while sending the terminal heartbeat", ex);
            }
        }
    }

    private String rawKeyMaterial(KeyManagement key) {
        return keyStoreManager.isEnabled()
                ? keyStoreManager.get(keyStoreManager.buildAlias(key.getSource(), key.getVendorCode(), key.getKeyType(), key.getKeyVersion()))
                : keyCipherService.decrypt(key.getKeyValue());
    }
}
