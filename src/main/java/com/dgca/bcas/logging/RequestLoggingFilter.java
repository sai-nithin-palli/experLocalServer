package com.dgca.bcas.logging;

import static com.dgca.bcas.logging.LogContext.ACCESS_LOG;
import static com.dgca.bcas.logging.LogContext.ADMIN;
import static com.dgca.bcas.logging.LogContext.AEP_DEVICE;
import static com.dgca.bcas.logging.LogContext.ALERT;
import static com.dgca.bcas.logging.LogContext.CENTRAL_TO_LOCAL;
import static com.dgca.bcas.logging.LogContext.DEVICE_STATUS;
import static com.dgca.bcas.logging.LogContext.HEARTBEAT;
import static com.dgca.bcas.logging.LogContext.INTERNAL;
import static com.dgca.bcas.logging.LogContext.KEY_SYNC;
import static com.dgca.bcas.logging.LogContext.MOCK_CENTRAL;
import static com.dgca.bcas.logging.LogContext.MOCK_VENDOR;
import static com.dgca.bcas.logging.LogContext.PEER_TO_LOCAL;
import static com.dgca.bcas.logging.LogContext.VENDOR_TO_LOCAL;

import java.io.IOException;
import java.util.Map;

import org.slf4j.Logger;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.dgca.bcas.constants.SecurityConstants;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Runs before Spring Security (-100) and SignatureVerificationFilter (@Order(1)) so every
 * line of a request carries requestId / flow / direction. Logs no headers other than the
 * vendor code and never the request body.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {
    private static Logger flowLog() {
        return FlowLoggers.current(RequestLoggingFilter.class);
    }

    private record Route(String flow, String direction, String prefix) {
    }

    private static final Route DEFAULT = new Route(null, INTERNAL, "REQ");

    // keys = request.getServletPath() (context path /BCAS not included)
    private static final Map<String, Route> ROUTES = Map.ofEntries(
            Map.entry("/syncDeviceHeartBeat",                          new Route(HEARTBEAT, VENDOR_TO_LOCAL, "HB")),
            Map.entry("/restService/mock-central/device-heartbeat",     new Route(HEARTBEAT, MOCK_CENTRAL, "HB")),
            Map.entry("/restService/mock-central/terminal-heartbeat",   new Route(HEARTBEAT, MOCK_CENTRAL, "THB")),
            Map.entry("/syncDeviceAccessLogs",                          new Route(ACCESS_LOG, VENDOR_TO_LOCAL, "AL")),
            Map.entry("/restService/mock-central/access-logs",          new Route(ACCESS_LOG, MOCK_CENTRAL, "AL")),
            Map.entry("/syncDeviceAlerts",                              new Route(ALERT, VENDOR_TO_LOCAL, "SA")),
            Map.entry("/restService/mock-central/security-logs",        new Route(ALERT, MOCK_CENTRAL, "SA")),
            Map.entry("/setBulkAEPData",                                new Route(AEP_DEVICE, CENTRAL_TO_LOCAL, "AEP")),
            Map.entry("/setDeviceDetails",                              new Route(AEP_DEVICE, CENTRAL_TO_LOCAL, "DEV")),
            Map.entry("/restService/mock-device/setBulkAEPData",        new Route(AEP_DEVICE, MOCK_VENDOR, "AEP")),
            Map.entry("/restService/mock-device/setDeviceDetails",      new Route(AEP_DEVICE, MOCK_VENDOR, "DEV")),
            Map.entry("/updateAEPDeviceSyncStatus",                     new Route(DEVICE_STATUS, VENDOR_TO_LOCAL, "DS")),
            Map.entry("/restService/mock-central/update-device-status", new Route(DEVICE_STATUS, MOCK_CENTRAL, "DS")),
            Map.entry("/setEncryptionKey",                              new Route(KEY_SYNC, PEER_TO_LOCAL, "KEY")),
            Map.entry("/addKey",                                        new Route(KEY_SYNC, ADMIN, "KEY")),
            Map.entry("/setDeviceKeySyncStatus",                        new Route(KEY_SYNC, VENDOR_TO_LOCAL, "KEY")),
            Map.entry("/restService/mock-central/device-key-sync",      new Route(KEY_SYNC, MOCK_CENTRAL, "KEY")),
            Map.entry("/restService/mock-central/set-encryption-key",   new Route(KEY_SYNC, MOCK_CENTRAL, "KEY")),
            Map.entry("/restService/mock-device/setEncryptionKey",      new Route(KEY_SYNC, MOCK_VENDOR, "KEY")),
            Map.entry("/syncAirportDetails",                            new Route(AEP_DEVICE, CENTRAL_TO_LOCAL, "AIR")),
            Map.entry("/restService/mock-device/syncAirportDetails",    new Route(AEP_DEVICE, MOCK_VENDOR, "AIR")));

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Route route = ROUTES.getOrDefault(request.getServletPath(), DEFAULT);
        long start = System.nanoTime();
        try (LogContext.Scope ignored = LogContext.open(route.flow(), route.direction(),
                LogContext.newId(route.prefix()))) {
            String vendor = request.getHeader(SecurityConstants.HEADER_VENDOR_CODE);
            flowLog().info(">>> {} {} from {} vendorCode={}", request.getMethod(), request.getRequestURI(),
                    request.getRemoteAddr(), vendor == null ? "-" : vendor.trim());
            try {
                chain.doFilter(request, response);
            } finally {
                flowLog().info("<<< {} {} status={} timeMs={}", request.getMethod(), request.getRequestURI(),
                        response.getStatus(), (System.nanoTime() - start) / 1_000_000);
            }
        }
    }
}
