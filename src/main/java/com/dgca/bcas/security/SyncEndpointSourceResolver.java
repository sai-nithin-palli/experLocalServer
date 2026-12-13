package com.dgca.bcas.security;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.dgca.bcas.enums.KeySource;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class SyncEndpointSourceResolver {

    // Add new sync endpoints here as they're built.
    // Anything NOT in this map is NOT signature-verified - fail-closed only applies to what's registered.
    private static final Map<String, KeySource> ENDPOINT_SOURCE_MAP = Map.of(
            "/setBulkAEPData",       KeySource.CENTRAL,
            "/setDeviceDetails",     KeySource.CENTRAL,
            "/syncDeviceAccessLogs", KeySource.VENDOR,
            "/syncDeviceAlerts",     KeySource.VENDOR,
            "/syncDeviceHeartBeat",  KeySource.VENDOR,
            "/setDeviceKeySyncStatus", KeySource.VENDOR,
            "/updateAEPDeviceSyncStatus", KeySource.VENDOR,
            "/syncAirportDetails",   KeySource.CENTRAL

    );

    public Optional<KeySource> resolve(String servletPath) {
        return Optional.ofNullable(ENDPOINT_SOURCE_MAP.get(servletPath));
    }

    @EventListener(ContextRefreshedEvent.class)
    public void verifyRegisteredPathsAreMapped(ContextRefreshedEvent event) {

        Set<String> mappedPaths = event.getApplicationContext()
                .getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class)
                .getHandlerMethods().keySet().stream()
                .filter(info -> info.getPathPatternsCondition() != null)
                .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
                .collect(Collectors.toSet());

        ENDPOINT_SOURCE_MAP.keySet().stream()
                .filter(path -> !mappedPaths.contains(path))
                .forEach(path -> log.error("Signature-protected path {} has no controller mapping -"
                        + " the filter guards nothing. Fix the path or remove it.", path));

        log.info("Signature filter active on {} of {} registered sync paths",
                ENDPOINT_SOURCE_MAP.keySet().stream().filter(mappedPaths::contains).count(),
                ENDPOINT_SOURCE_MAP.size());

    }
}
