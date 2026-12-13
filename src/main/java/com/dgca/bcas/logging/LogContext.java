package com.dgca.bcas.logging;

import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.MDC;

public final class LogContext {
    private static Logger flowLog() {
        return FlowLoggers.current(LogContext.class);
    }

    public static final String REQUEST_ID = "requestId";
    public static final String FLOW = "flow";
    public static final String DIRECTION = "direction";

    // flow values = log file names
    public static final String HEARTBEAT = "heartbeat";
    public static final String ACCESS_LOG = "access-log";
    public static final String ALERT = "alert";
    public static final String AEP_DEVICE = "aep-device";
    public static final String DEVICE_STATUS = "device-status";
    public static final String KEY_SYNC = "key-sync";

    // directions
    public static final String VENDOR_TO_LOCAL = "VENDOR->LOCAL";
    public static final String LOCAL_TO_CENTRAL = "LOCAL->CENTRAL";
    public static final String CENTRAL_TO_LOCAL = "CENTRAL->LOCAL";
    public static final String LOCAL_TO_VENDOR = "LOCAL->VENDOR";
    public static final String PEER_TO_LOCAL = "PEER->LOCAL";
    public static final String ADMIN = "ADMIN";
    public static final String MOCK_CENTRAL = "MOCK-CENTRAL";
    public static final String MOCK_VENDOR = "MOCK-VENDOR";
    public static final String INTERNAL = "INTERNAL";


    /** try-with-resources handle; close() restores the MDC exactly as it was. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private LogContext() {
    }

    public static Scope open(String flow, String direction, String requestId) {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        if (flow != null) {
            MDC.put(FLOW, flow);
        } else {
            MDC.remove(FLOW);
        }
        MDC.put(DIRECTION, direction);
        MDC.put(REQUEST_ID, clean(requestId));
        return () -> {
            if (previous == null || previous.isEmpty()) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        };
    }

    public static String newId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** Stored id if present, else PREFIX-S<syncId>. */
    public static String idOr(String storedId, String prefix, Long syncId) {
        return (storedId != null && !storedId.isBlank()) ? storedId : prefix + "-S" + syncId;
    }

    /** Switch the current request id to the caller's own id (from the DTO) and log the link once. */
    public static void bindRequestId(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        String previous = MDC.get(REQUEST_ID);
        String cleaned = clean(id);
        if (cleaned.equals(previous)) {
            return;
        }
        MDC.put(REQUEST_ID, cleaned);
        flowLog().info("Request id bound (http trace id was {})", previous);
    }

    /** External ids: strip CR/LF/TAB (log injection) and cap length. */
    private static String clean(String id) {
        if (id == null) {
            return "SYSTEM";
        }
        String c = id.replaceAll("[\\r\\n\\t]", "_").trim();
        return c.length() > 64 ? c.substring(0, 64) : c;
    }
}
