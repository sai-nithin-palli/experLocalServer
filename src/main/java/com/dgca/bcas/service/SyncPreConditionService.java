package com.dgca.bcas.service;



import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.security.KeyManagementService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class SyncPreConditionService {
    private static Logger flowLog() {
        return FlowLoggers.current(SyncPreConditionService.class);
    }

    private final KeySyncStateService keySyncStateService;
    private final KeyManagementService keyManagementService;

    /**
     * Checks that BOTH keys this record depends on have reached the target destination:
     *
     * 1. the SECRET key the payload was encrypted with - the destination cannot decrypt without it
     * 2. our own active signing PUBLIC key - the destination cannot verify our signature without it
     *
     * Check 2 matters because a local key rotation activates the new PRIVATE key immediately,
     * while its PUBLIC half only reaches the peer via KeySyncScheduler. Signing in that window
     * gets every request rejected with 401, which the schedulers classify as a permanent failure.
     *
     * Call this BEFORE sending any inbox record outbound.
     *
     * @param encryptionKey  the key from inbox.getPayload().getEncryptionKey()
     * @param destination    where the record is headed (CENTRAL or VENDOR)
     * @param syncId         for logging
     * @param schedulerName  for logging
     * @return true  → safe to send (both keys are at destination)
     *         false → defer this record (retried on the next tick, nothing marked FAILED)
     */
    public boolean isDestinationReadyForKey(
            KeyManagement encryptionKey,
            KeySource destination,
            Long syncId,
            String schedulerName
    ) {
        if (encryptionKey == null) {
            flowLog().warn("[{}] SyncId={} — encryption key is null, deferring",
                    schedulerName, syncId);
            return false;
        }

        if (!keySyncStateService.isKeyPresentInDestination(
                encryptionKey, destination)) {
            flowLog().info("[{}] Deferring SyncId={} — key version={} "
                            + "not yet synced to {}",
                    schedulerName,
                    syncId,
                    encryptionKey.getKeyVersion(),
                    destination);
            return false;
        }

        /*
         * Check if ANY valid signing key has been synced to the destination.
         * SignedRestClient will automatically fall back to the highest synced private key.
         */
        if (!keySyncStateService.isDestinationValidationEnabled()) {
             // If validation is disabled, let SignedRestClient fall back to the latest active key
        } else if (!keyManagementService.hasSyncedSigningKey(destination)) {
            flowLog().info("[{}] Deferring SyncId={} — NO local signing public key "
                            + "has ever been explicitly synced to {}",
                    schedulerName,
                    syncId,
                    destination);
            return false;
        }

        return true;
    }
}
