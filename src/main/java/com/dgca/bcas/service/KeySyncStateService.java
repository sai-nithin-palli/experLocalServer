package com.dgca.bcas.service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.entity.sync.KeySyncOutbox;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeySyncStatus;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.KeySyncOutboxRepository;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.security.KeyManagementService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class KeySyncStateService {
        private static final Logger keySyncLogger = FlowLoggers.keySync(KeySyncStateService.class);

        private static final int MAX_ERROR_LENGTH = 1000;
        private static final int BATCH_SIZE = 50;

        private final KeySyncOutboxRepository repository;

        private final KeyManagementService keyManagementService;
        private final KeyManagementRepository keyManagementRepository;
        private final com.dgca.bcas.security.KeyStoreManager keyStoreManager;

        @Value("${key.destination.validation.enabled:false}")
        private boolean destinationValidationEnabled;

        public boolean isDestinationValidationEnabled() {
                return destinationValidationEnabled;
        }

        @Transactional(readOnly = true)
        public List<KeySyncOutbox> fetchByStatus(KeySyncStatus status, LocalDateTime cutoff, Long afterSyncId) {
                return repository.fetchByStatus(
                                status,
                                cutoff,
                                afterSyncId,
                                PageRequest.of(0, BATCH_SIZE));
        }

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public void markSynced(Long syncId) {
                KeySyncOutbox row = findById(syncId);

                row.setSyncStatus(KeySyncStatus.SYNCED);
                row.setSyncedAt(LocalDateTime.now(ZoneId.systemDefault()));
                row.setNextRetryAt(null);
                row.setErrorMessage(null);

                repository.save(row);

                if (row.getKey().getSource() == KeySource.LOCAL_SERVER
                        && row.getKey().getKeyType() == KeyType.Loc_Public) {
                        keyManagementService.evictHighestSyncedKeyCache(row.getDestination());
                }

                // Auto-provision vendor transport secret or KEK from Central's key
                createVendorKeyMirrorIfNeeded(row);
        }

        /**
         * After Central SECRET or KEK key is successfully synced to a vendor,
         * create a mirrored key_management row (source=VENDOR, same key material)
         * so the vendor's key is recorded in key_management and KeyStore.
         */
        private void createVendorKeyMirrorIfNeeded(KeySyncOutbox row) {
                KeyManagement centralKey = row.getKey();

                if (centralKey.getSource() != KeySource.CENTRAL
                                || (centralKey.getKeyType() != KeyType.SECRET && centralKey.getKeyType() != KeyType.KEK)
                                || row.getDestination() != KeySource.VENDOR) {
                        return;
                }

                String targetVendorCode = row.getTargetVendorCode() != null
                                ? row.getTargetVendorCode()
                                : centralKey.getVendorCode();

                KeyType keyType = centralKey.getKeyType();

                // Idempotency: skip if vendor row already exists
                Optional<KeyManagement> existing = keyManagementRepository
                                .findBySourceAndVendorCodeAndKeyVersionAndKeyType(
                                                KeySource.VENDOR, targetVendorCode,
                                                centralKey.getKeyVersion(), keyType);

                if (existing.isPresent()) {
                        keySyncLogger.info("Vendor {} mirror already exists for vendorCode={}, keyVersion={}",
                                        keyType, targetVendorCode, centralKey.getKeyVersion());
                        return;
                }

                KeyManagement vendorMirror = keyManagementRepository.save(
                                KeyManagement.builder()
                                                .source(KeySource.VENDOR)
                                                .vendorCode(targetVendorCode)
                                                .keyVersion(centralKey.getKeyVersion())
                                                .keyType(keyType)
                                                .algorithm(centralKey.getAlgorithm())
                                                .keyValue(centralKey.getKeyValue())
                                                .build());

                // Also mirror into the Java KeyStore if enabled
                if (keyStoreManager.isEnabled()) {
                        String centralAlias = keyStoreManager.buildAlias(
                                        centralKey.getSource(), centralKey.getVendorCode(),
                                        centralKey.getKeyType(), centralKey.getKeyVersion());
                        String vendorAlias = keyStoreManager.buildAlias(
                                        KeySource.VENDOR, targetVendorCode,
                                        keyType, centralKey.getKeyVersion());
                        keyStoreManager.put(vendorAlias, keyStoreManager.get(centralAlias));
                }

                keySyncLogger.info("Created vendor {} mirror: keyId={}, vendorCode={}, keyVersion={}",
                                keyType, vendorMirror.getKeyId(), targetVendorCode, centralKey.getKeyVersion());
        }

        // FAILED rows are picked up again by the FAILED phase of every KeySyncScheduler run.
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public void markFailed(
                        Long syncId,
                        String errorMessage) {
                KeySyncOutbox row = findById(syncId);

                row.setSyncStatus(KeySyncStatus.FAILED);
                row.setRetryCount(row.getRetryCount() + 1);
                row.setNextRetryAt(null);
                row.setErrorMessage(
                                sanitize(errorMessage));

                repository.save(row);
        }

        @Transactional(readOnly = true)
        public boolean isKeyPresentInDestination(
                        KeyManagement encryptionKey,
                        KeySource destination) {
                if (!destinationValidationEnabled) {
                        return true;
                }

                if (encryptionKey == null) {
                        return false;
                }

                if (destination == null
                                || destination == KeySource.LOCAL_SERVER) {
                        return false;
                }

                if (encryptionKey.getSource() == destination) {
                        return true;
                }

                return repository
                                .existsByKeyKeyIdAndDestinationAndSyncStatus(
                                                encryptionKey.getKeyId(),
                                                destination,
                                                KeySyncStatus.SYNCED);
        }

        private KeySyncOutbox findById(Long syncId) {
                return repository.findById(syncId)
                                .orElseThrow(
                                                () -> new IllegalArgumentException(
                                                                "Key-sync outbox record not found: "
                                                                                + syncId));
        }

        private String sanitize(String message) {
                String value = message == null || message.isBlank()
                                ? "Key synchronization failed"
                                : message.trim();

                return value.length() <= MAX_ERROR_LENGTH
                                ? value
                                : value.substring(
                                                0,
                                                MAX_ERROR_LENGTH);
        }
}
