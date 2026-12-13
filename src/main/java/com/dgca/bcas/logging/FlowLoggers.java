package com.dgca.bcas.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * One named logger per flow. Logger name = "<FLOW>.<ClassSimpleName>", e.g. HEARTBEAT.DeviceHeartBeatSyncScheduler.
 * logback-spring.xml routes each "<FLOW>" logger (and its children) to that flow's file.
 */
public final class FlowLoggers {

    public static final String HEARTBEAT_LOGGER = "HEARTBEAT";
    public static final String ACCESS_LOG_LOGGER = "ACCESS_LOG";
    public static final String ALERT_LOGGER = "ALERT";
    public static final String AEP_DEVICE_LOGGER = "AEP_DEVICE";
    public static final String DEVICE_STATUS_LOGGER = "DEVICE_STATUS";
    public static final String KEY_SYNC_LOGGER = "KEY_SYNC";

    private FlowLoggers() {
    }

    public static Logger heartbeat(Class<?> c)    { return of(HEARTBEAT_LOGGER, c); }
    public static Logger accessLog(Class<?> c)    { return of(ACCESS_LOG_LOGGER, c); }
    public static Logger alert(Class<?> c)        { return of(ALERT_LOGGER, c); }
    public static Logger aepDevice(Class<?> c)    { return of(AEP_DEVICE_LOGGER, c); }
    public static Logger deviceStatus(Class<?> c) { return of(DEVICE_STATUS_LOGGER, c); }
    public static Logger keySync(Class<?> c)      { return of(KEY_SYNC_LOGGER, c); }

    /**
     * For classes shared by every flow: the logger of the flow the current request / scheduler record belongs to
     * (read from the MDC "flow" value set by RequestLoggingFilter and the scheduler scopes).
     * Outside any flow it returns the plain class logger, which goes to application.log.
     */
    public static Logger current(Class<?> c) {
        String flow = MDC.get(LogContext.FLOW);
        if (flow == null) {
            return LoggerFactory.getLogger(c);
        }
        return switch (flow) {
            case LogContext.HEARTBEAT -> heartbeat(c);
            case LogContext.ACCESS_LOG -> accessLog(c);
            case LogContext.ALERT -> alert(c);
            case LogContext.AEP_DEVICE -> aepDevice(c);
            case LogContext.DEVICE_STATUS -> deviceStatus(c);
            case LogContext.KEY_SYNC -> keySync(c);
            default -> LoggerFactory.getLogger(c);
        };
    }

    private static Logger of(String flow, Class<?> c) {
        return LoggerFactory.getLogger(flow + "." + c.getSimpleName());
    }
}
