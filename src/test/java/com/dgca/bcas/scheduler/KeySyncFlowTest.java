package com.dgca.bcas.scheduler;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import com.dgca.bcas.dto.request.SetEncryptionKeyRequestDTO;
import com.dgca.bcas.dto.response.SetEncryptionKeyResponseDTO;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.entity.sync.KeySyncOutbox;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeySyncStatus;
import com.dgca.bcas.enums.KeyType;
import com.dgca.bcas.repository.KeyManagementRepository;
import com.dgca.bcas.repository.KeySyncOutboxRepository;
import com.dgca.bcas.security.KeyManagementService;
import com.dgca.bcas.security.SignedRestClient;
import com.dgca.bcas.security.KeyStoreManager;
import com.dgca.bcas.service.KeySyncOutboxService;
import com.dgca.bcas.service.KeySyncPushService;
import com.dgca.bcas.service.KeySyncStateService;
import com.dgca.bcas.service.SyncPreConditionService;
import com.dgca.bcas.exception.KeyNotProvisionedException;

@ExtendWith(MockitoExtension.class)
class KeySyncFlowTest {

    @Mock
    private KeySyncOutboxRepository outboxRepository;
    
    @Mock
    private KeyManagementRepository keyManagementRepository;

    @Mock
    private KeyManagementService keyManagementService;

    @Mock
    private KeySyncPushService pushService;

    @Mock
    private SignedRestClient signedRestClient;

    @Mock
    private KeyStoreManager keyStoreManager;

    private KeySyncOutboxService outboxService;
    private KeySyncStateService stateService;
    private KeySyncScheduler scheduler;

    // RAM table storage for outbox
    private List<KeySyncOutbox> ramOutboxTable = new ArrayList<>();
    private long idCounter = 1;

    @BeforeEach
    void setUp() {
        ramOutboxTable.clear();

        stateService = new KeySyncStateService(outboxRepository, keyManagementService, keyManagementRepository, keyStoreManager);
        outboxService = new KeySyncOutboxService(outboxRepository, keyManagementRepository);
        scheduler = new KeySyncScheduler(stateService, pushService, signedRestClient);

        lenient().when(outboxRepository.save(any(KeySyncOutbox.class))).thenAnswer(invocation -> {
            KeySyncOutbox entity = invocation.getArgument(0);
            if (entity.getSyncId() == null) {
                entity.setSyncId(idCounter++);
                ramOutboxTable.add(entity);
            } else {
                for (int i = 0; i < ramOutboxTable.size(); i++) {
                    if (ramOutboxTable.get(i).getSyncId().equals(entity.getSyncId())) {
                        ramOutboxTable.set(i, entity);
                        break;
                    }
                }
            }
            return entity;
        });

        lenient().when(outboxRepository.findById(any(Long.class))).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            return ramOutboxTable.stream().filter(e -> e.getSyncId().equals(id)).findFirst();
        });

        lenient().when(outboxRepository.fetchByStatus(any(), any(), any(), any())).thenAnswer(invocation -> {
            KeySyncStatus status = invocation.getArgument(0);
            Long afterSyncId = invocation.getArgument(2);
            return ramOutboxTable.stream()
                .filter(e -> e.getSyncStatus() == status && e.getSyncId() > afterSyncId)
                .toList();
        });
    }

    @Test
    void testPositiveFlow_CentralSecretToVendors() {
        // 1. A new SECRET key is generated at CENTRAL
        KeyManagement centralKey = new KeyManagement();
        centralKey.setKeyId(100L);
        centralKey.setSource(KeySource.CENTRAL);
        centralKey.setKeyType(KeyType.SECRET);
        centralKey.setKeyVersion("V1");
        
        when(keyManagementRepository.findDistinctVendorCodesBySource(KeySource.VENDOR))
            .thenReturn(List.of("VENDOR_A", "VENDOR_B"));

        // Step A: Save key and invoke outbox service
        outboxService.createSyncRecords(centralKey);

        assertEquals(2, ramOutboxTable.size());
        assertEquals(KeySource.VENDOR, ramOutboxTable.get(0).getDestination());
        assertEquals("VENDOR_A", ramOutboxTable.get(0).getTargetVendorCode());
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(0).getSyncStatus());

        // Step B: Mock the destination returning SUCCESS
        SetEncryptionKeyResponseDTO successResponse = new SetEncryptionKeyResponseDTO();
        successResponse.setStatus("SUCCESS");
        
        when(pushService.resolveTransportSecret(any(), any())).thenReturn(new KeyManagement());
        when(pushService.buildRequest(any(), any())).thenReturn(new SetEncryptionKeyRequestDTO());
        when(pushService.resolveUrl(any())).thenReturn("http://dummy-url");
        when(signedRestClient.post(any(), any(), any(), any(), any()))
            .thenReturn(ResponseEntity.ok(successResponse));

        // Mock mirror row creation
        when(keyManagementRepository.findBySourceAndVendorCodeAndKeyVersionAndKeyType(
            eq(KeySource.VENDOR), anyString(), eq("V1"), eq(KeyType.SECRET)
        )).thenReturn(Optional.empty());

        when(keyManagementRepository.save(any(KeyManagement.class))).thenAnswer(i -> {
            KeyManagement km = i.getArgument(0);
            km.setKeyId(999L);
            return km;
        });

        // Step C: Run the scheduler
        scheduler.scheduleKeySync();

        // Verify the RAM table shows both records as SYNCED
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(0).getSyncStatus());
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(1).getSyncStatus());
        assertNotNull(ramOutboxTable.get(0).getSyncedAt());

        // Verify that vendor mirror rows were created for both vendors
        verify(keyManagementRepository, times(2)).save(any(KeyManagement.class));
    }

    @Test
    void testNegativeFlow_NetworkFailure_ShouldMarkFailedAndStopRun() {
        KeyManagement localKey = new KeyManagement();
        localKey.setKeyId(400L);
        localKey.setSource(KeySource.LOCAL_SERVER);
        localKey.setKeyType(KeyType.Loc_Public);
        
        outboxService.createSyncRecords(localKey);
        
        assertEquals(2, ramOutboxTable.size()); // CENTRAL + DEFAULT_VENDOR fallback
        assertEquals(KeySource.CENTRAL, ramOutboxTable.get(0).getDestination());
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(0).getSyncStatus());

        when(pushService.resolveTransportSecret(any(), any())).thenReturn(new KeyManagement());
        when(pushService.buildRequest(any(), any())).thenReturn(new SetEncryptionKeyRequestDTO());
        when(pushService.resolveUrl(any())).thenReturn("http://central-url");
        
        when(signedRestClient.post(any(), any(), any(), any(), any()))
            .thenThrow(new ResourceAccessException("Connection refused"));

        scheduler.scheduleKeySync();

        // Destination down: first row FAILED, run stopped, so the second row is still READY
        // and the FAILED phase did not run.
        assertEquals(KeySyncStatus.FAILED, ramOutboxTable.get(0).getSyncStatus());
        assertEquals(1, ramOutboxTable.get(0).getRetryCount());
        assertTrue(ramOutboxTable.get(0).getErrorMessage().contains("Connection refused"));
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(1).getSyncStatus());
    }

    @Test
    void testMissingTransportSecret_MarksFailedAndContinues() {
        KeyManagement localKey = new KeyManagement();
        localKey.setKeyId(400L);
        localKey.setSource(KeySource.LOCAL_SERVER);
        localKey.setKeyType(KeyType.Loc_Public);
        
        outboxService.createSyncRecords(localKey);
        
        assertEquals(2, ramOutboxTable.size()); 
        assertEquals(KeySource.CENTRAL, ramOutboxTable.get(0).getDestination());
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(0).getSyncStatus());

        when(pushService.resolveTransportSecret(any(), any()))
            .thenThrow(new KeyNotProvisionedException("ERR_NO_KEY", "No transport secret found"));

        scheduler.scheduleKeySync();

        // Not a destination outage, so the run continues: both rows FAILED in the READY phase
        // and tried once more in the FAILED phase of the same run, like the other schedulers.
        assertEquals(KeySyncStatus.FAILED, ramOutboxTable.get(0).getSyncStatus());
        assertEquals(KeySyncStatus.FAILED, ramOutboxTable.get(1).getSyncStatus());
        assertEquals(2, ramOutboxTable.get(0).getRetryCount());
        assertNull(ramOutboxTable.get(0).getNextRetryAt());
    }

    @Test
    void testFailedKeyIsRetriedOnNextRun() {
        KeyManagement vendorKey = new KeyManagement();
        vendorKey.setKeyId(300L);
        vendorKey.setSource(KeySource.VENDOR);
        vendorKey.setVendorCode("VENDOR_A");
        vendorKey.setKeyType(KeyType.Ven_Public);
        vendorKey.setKeyVersion("VEN_V1");

        outboxService.createSyncRecords(vendorKey);
        assertEquals(1, ramOutboxTable.size());

        SetEncryptionKeyResponseDTO failure = new SetEncryptionKeyResponseDTO();
        failure.setStatus("FAILURE");
        failure.setErrorMessage("Central validation failure");
        SetEncryptionKeyResponseDTO success = new SetEncryptionKeyResponseDTO();
        success.setStatus("SUCCESS");

        when(pushService.resolveTransportSecret(any(), any())).thenReturn(new KeyManagement());
        when(pushService.buildRequest(any(), any())).thenReturn(new SetEncryptionKeyRequestDTO());
        when(pushService.resolveUrl(any())).thenReturn("http://central-url");
        when(signedRestClient.post(any(), any(), any(), any(), any()))
            .thenReturn(ResponseEntity.ok(failure))
            .thenReturn(ResponseEntity.ok(failure))
            .thenReturn(ResponseEntity.ok(success));

        // Run 1: READY phase fails, FAILED phase fails again.
        scheduler.scheduleKeySync();
        assertEquals(KeySyncStatus.FAILED, ramOutboxTable.get(0).getSyncStatus());
        assertEquals(2, ramOutboxTable.get(0).getRetryCount());
        assertEquals("Central validation failure", ramOutboxTable.get(0).getErrorMessage());

        // Run 2: nothing READY, the FAILED phase retries the key and it is delivered.
        scheduler.scheduleKeySync();
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(0).getSyncStatus());
        assertNotNull(ramOutboxTable.get(0).getSyncedAt());
        assertNull(ramOutboxTable.get(0).getErrorMessage());
    }

    @Test
    void testPositiveFlow_LocalServerToCentralAndVendors() {
        // 1. A new PUBLIC key is generated at LOCAL_SERVER
        KeyManagement localKey = new KeyManagement();
        localKey.setKeyId(400L);
        localKey.setSource(KeySource.LOCAL_SERVER);
        localKey.setKeyType(KeyType.Loc_Public);
        
        when(keyManagementRepository.findDistinctVendorCodesBySource(KeySource.VENDOR))
            .thenReturn(List.of("VENDOR_X"));

        // Step A: Save key and invoke outbox service
        outboxService.createSyncRecords(localKey);

        // Should create 2 records: one for CENTRAL, one for VENDOR_X
        assertEquals(2, ramOutboxTable.size());
        
        boolean hasCentral = ramOutboxTable.stream().anyMatch(o -> o.getDestination() == KeySource.CENTRAL);
        boolean hasVendor = ramOutboxTable.stream().anyMatch(o -> o.getDestination() == KeySource.VENDOR && "VENDOR_X".equals(o.getTargetVendorCode()));
        assertTrue(hasCentral);
        assertTrue(hasVendor);
        
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(0).getSyncStatus());
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(1).getSyncStatus());

        // Step B: Mock the destination returning SUCCESS
        SetEncryptionKeyResponseDTO successResponse = new SetEncryptionKeyResponseDTO();
        successResponse.setStatus("SUCCESS");
        
        when(pushService.resolveTransportSecret(any(), any())).thenReturn(new KeyManagement());
        when(pushService.buildRequest(any(), any())).thenReturn(new SetEncryptionKeyRequestDTO());
        when(pushService.resolveUrl(any())).thenReturn("http://dummy-url");
        when(signedRestClient.post(any(), any(), any(), any(), any()))
            .thenReturn(ResponseEntity.ok(successResponse));

        // Step C: Run the scheduler
        scheduler.scheduleKeySync();

        // Verify both records are marked SYNCED
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(0).getSyncStatus());
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(1).getSyncStatus());
        assertNotNull(ramOutboxTable.get(0).getSyncedAt());
        assertNotNull(ramOutboxTable.get(1).getSyncedAt());
    }

    @Test
    void testPositiveFlow_CentralKekToVendors() {
        // 1. A new KEK key is received from CENTRAL
        KeyManagement centralKey = new KeyManagement();
        centralKey.setKeyId(200L);
        centralKey.setSource(KeySource.CENTRAL);
        centralKey.setKeyType(KeyType.KEK);
        centralKey.setKeyVersion("KEK_V1");

        when(keyManagementRepository.findDistinctVendorCodesBySource(KeySource.VENDOR))
            .thenReturn(List.of("VENDOR_A", "VENDOR_B"));

        // Step A: Invoke outbox service to enqueue sync records for all vendors
        outboxService.createSyncRecords(centralKey);

        assertEquals(2, ramOutboxTable.size());
        assertEquals(KeySource.VENDOR, ramOutboxTable.get(0).getDestination());
        assertEquals("VENDOR_A", ramOutboxTable.get(0).getTargetVendorCode());
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(0).getSyncStatus());

        // Step B: Mock destination returning SUCCESS
        SetEncryptionKeyResponseDTO successResponse = new SetEncryptionKeyResponseDTO();
        successResponse.setStatus("SUCCESS");

        when(pushService.resolveTransportSecret(any(), any())).thenReturn(new KeyManagement());
        when(pushService.buildRequest(any(), any())).thenReturn(new SetEncryptionKeyRequestDTO());
        when(pushService.resolveUrl(any())).thenReturn("http://dummy-url");
        when(signedRestClient.post(any(), any(), any(), any(), any()))
            .thenReturn(ResponseEntity.ok(successResponse));

        // Mock mirror row check for KEK
        when(keyManagementRepository.findBySourceAndVendorCodeAndKeyVersionAndKeyType(
            eq(KeySource.VENDOR), anyString(), eq("KEK_V1"), eq(KeyType.KEK)
        )).thenReturn(Optional.empty());

        when(keyManagementRepository.save(any(KeyManagement.class))).thenAnswer(i -> {
            KeyManagement km = i.getArgument(0);
            km.setKeyId(888L);
            return km;
        });

        // Step C: Run scheduler
        scheduler.scheduleKeySync();

        // Verify outbox status is SYNCED
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(0).getSyncStatus());
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(1).getSyncStatus());

        // Verify that vendor mirror rows with KEK were saved for both vendors
        verify(keyManagementRepository, times(2)).save(argThat(km ->
            km.getSource() == KeySource.VENDOR && km.getKeyType() == KeyType.KEK && "KEK_V1".equals(km.getKeyVersion())
        ));
    }

    @Test
    void testDataIsDeferredUntilFailedKeyIsRetriedAndSynced() {
        // The pre-send check that every data scheduler runs before forwarding a record.
        SyncPreConditionService preCondition = new SyncPreConditionService(stateService, keyManagementService);
        ReflectionTestUtils.setField(stateService, "destinationValidationEnabled", true);
        when(keyManagementService.hasSyncedSigningKey(KeySource.VENDOR)).thenReturn(true);
        when(outboxRepository.existsByKeyKeyIdAndDestinationAndSyncStatus(any(), any(), any())).thenAnswer(i ->
            ramOutboxTable.stream().anyMatch(o -> o.getKey().getKeyId().equals(i.getArgument(0))
                && o.getDestination() == i.getArgument(1)
                && o.getSyncStatus() == i.getArgument(2)));

        // Central SECRET that AEP data is encrypted with; it must reach VENDOR_A first.
        KeyManagement centralSecret = new KeyManagement();
        centralSecret.setKeyId(100L);
        centralSecret.setSource(KeySource.CENTRAL);
        centralSecret.setKeyType(KeyType.SECRET);
        centralSecret.setKeyVersion("V1");
        when(keyManagementRepository.findDistinctVendorCodesBySource(KeySource.VENDOR)).thenReturn(List.of("VENDOR_A"));
        outboxService.createSyncRecords(centralSecret);

        SetEncryptionKeyResponseDTO failure = new SetEncryptionKeyResponseDTO();
        failure.setStatus("FAILURE");
        SetEncryptionKeyResponseDTO success = new SetEncryptionKeyResponseDTO();
        success.setStatus("SUCCESS");
        when(pushService.resolveTransportSecret(any(), any())).thenReturn(new KeyManagement());
        when(pushService.buildRequest(any(), any())).thenReturn(new SetEncryptionKeyRequestDTO());
        when(pushService.resolveUrl(any())).thenReturn("http://vendor-url");
        when(signedRestClient.post(any(), any(), any(), any(), any()))
            .thenReturn(ResponseEntity.ok(failure))
            .thenReturn(ResponseEntity.ok(failure))
            .thenReturn(ResponseEntity.ok(success));
        when(keyManagementRepository.save(any(KeyManagement.class))).thenAnswer(i -> i.getArgument(0));

        // Run 1: key push fails -> FAILED -> data for VENDOR_A must still be held back.
        scheduler.scheduleKeySync();
        assertEquals(KeySyncStatus.FAILED, ramOutboxTable.get(0).getSyncStatus());
        assertFalse(preCondition.isDestinationReadyForKey(centralSecret, KeySource.VENDOR, 1L, "AEPSyncScheduler"));

        // Run 2: FAILED phase retries the key -> SYNCED -> data can now be sent.
        scheduler.scheduleKeySync();
        assertEquals(KeySyncStatus.SYNCED, ramOutboxTable.get(0).getSyncStatus());
        assertTrue(preCondition.isDestinationReadyForKey(centralSecret, KeySource.VENDOR, 1L, "AEPSyncScheduler"));
    }

    @Test
    void testPositiveFlow_VendorPublicKeyToCentral() {
        KeyManagement vendorKey = new KeyManagement();
        vendorKey.setKeyId(300L);
        vendorKey.setSource(KeySource.VENDOR);
        vendorKey.setVendorCode("VENDOR_A");
        vendorKey.setKeyType(KeyType.Ven_Public);
        vendorKey.setKeyVersion("VEN_V1");

        outboxService.createSyncRecords(vendorKey);

        assertEquals(1, ramOutboxTable.size());
        assertEquals(KeySource.CENTRAL, ramOutboxTable.get(0).getDestination());
        assertEquals(KeySyncStatus.READY, ramOutboxTable.get(0).getSyncStatus());
    }
}


