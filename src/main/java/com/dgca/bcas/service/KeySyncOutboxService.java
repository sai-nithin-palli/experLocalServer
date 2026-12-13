package com.dgca.bcas.service;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.entity.sync.KeySyncOutbox;
import com.dgca.bcas.enums.KeySource;

import com.dgca.bcas.enums.KeySyncStatus;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.repository.KeySyncOutboxRepository;
import lombok.RequiredArgsConstructor;
import java.util.List;

@Service
@RequiredArgsConstructor
public class KeySyncOutboxService {

    private static final KeySource CENTRAL = KeySource.CENTRAL;
    private static final KeySource DEFAULT_VENDOR = KeySource.VENDOR;

    private final KeySyncOutboxRepository keySyncOutboxRepository;
    private final KeyManagementRepository keyManagementRepository;

    public void createSyncRecords(KeyManagement key) {

        if (key.getKeyType() == KeyType.Loc_Private) {
            return;
        }

        if (key.getSource() == KeySource.CENTRAL) {
            pushToAllVendors(key);
            return;
        }

        if (key.getSource() == KeySource.VENDOR) {
            createRecord(key, CENTRAL, null);
            return;
        }

        if (key.getSource() == KeySource.LOCAL_SERVER) {
            createRecord(key, CENTRAL, null);
            pushToAllVendors(key);
        }
    }

    private void pushToAllVendors(KeyManagement key) {
        List<String> vendorCodes = keyManagementRepository.findDistinctVendorCodesBySource(KeySource.VENDOR);
        if (vendorCodes.isEmpty()) {
            // Fallback if no vendors exist yet
            createRecord(key, DEFAULT_VENDOR, null);
        } else {
            for (String vc : vendorCodes) {
                createRecord(key, DEFAULT_VENDOR, vc);
            }
        }
    }

    private void createRecord(KeyManagement key, KeySource destination, String targetVendorCode) {
        keySyncOutboxRepository.save(
                KeySyncOutbox.builder()
                        .key(key)
                        .destination(destination)
                        .targetVendorCode(targetVendorCode)
                        .syncStatus(KeySyncStatus.READY)
                        .build()
        );
    }
}
