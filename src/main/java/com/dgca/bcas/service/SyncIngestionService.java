package com.dgca.bcas.service;


import java.time.LocalDateTime;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.dgca.bcas.dto.request.AccessLogDTO;
import com.dgca.bcas.dto.request.AirportSyncRequestDTO;
import com.dgca.bcas.dto.request.AlertSyncRequestDTO;
import com.dgca.bcas.dto.request.DeviceHeartBeatRequestDTO;
import com.dgca.bcas.dto.request.DeviceRegisterRequestDTO;
import com.dgca.bcas.dto.request.SetDeviceKeySyncStatusRequestDTO;
import com.dgca.bcas.dto.request.UpdateDeviceStatusRequestDTO;
import com.dgca.bcas.dto.response.AccessLogSyncResponseDTO;
import com.dgca.bcas.dto.response.AlertSyncResponseDTO;
import com.dgca.bcas.dto.response.DeviceHeartBeatResponseDTO;
import com.dgca.bcas.dto.response.SetDeviceKeySyncStatusResponseDTO;
import com.dgca.bcas.dto.response.UpdateDeviceStatusResponseDTO;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.entity.sync.SyncAccessInboxDevice;
import com.dgca.bcas.entity.sync.SyncAccessOutboxCentral;
import com.dgca.bcas.entity.sync.SyncAccessPayloadStore;
import com.dgca.bcas.entity.sync.SyncHeartbeatInboxDevice;
import com.dgca.bcas.entity.sync.SyncHeartbeatOutboxCentral;
import com.dgca.bcas.entity.sync.SyncHeartbeatPayloadStore;
import com.dgca.bcas.entity.sync.SyncInboxCentral;
import com.dgca.bcas.entity.sync.SyncInboxDevice;
import com.dgca.bcas.entity.sync.SyncOutboxCentral;
import com.dgca.bcas.entity.sync.SyncOutboxDevice;
import com.dgca.bcas.entity.sync.SyncPayloadStore;
import com.dgca.bcas.enums.DeviceSyncStatus;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.enums.SyncStatus;
import com.dgca.bcas.enums.SyncType;
import com.dgca.bcas.logging.FlowLoggers;
import com.dgca.bcas.repository.SyncAccessInboxDeviceRepository;
import com.dgca.bcas.repository.SyncAccessOutboxCentralRepository;
import com.dgca.bcas.repository.SyncAccessPayloadStoreRepository;
import com.dgca.bcas.repository.SyncHeartbeatInboxDeviceRepository;
import com.dgca.bcas.repository.SyncHeartbeatOutboxCentralRepository;
import com.dgca.bcas.repository.SyncHeartbeatPayloadStoreRepository;
import com.dgca.bcas.repository.SyncInboxCentralRepository;
import com.dgca.bcas.repository.SyncInboxDeviceRepository;
import com.dgca.bcas.repository.SyncOutboxCentralRepository;
import com.dgca.bcas.repository.SyncOutboxDeviceRepository;
import com.dgca.bcas.repository.SyncPayloadStoreRepository;
import com.dgca.bcas.logging.LogContext;
import com.dgca.bcas.security.SyncRequestHeaderProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class SyncIngestionService {
    private static Logger flowLog() {
        return FlowLoggers.current(SyncIngestionService.class);
    }

    private final SyncPayloadStoreRepository syncPayloadStoreRepository;
    private final SyncInboxCentralRepository syncInboxCentralRepository;
    private final SyncInboxDeviceRepository syncInboxDeviceRepository;
    private final SyncOutboxCentralRepository syncOutboxCentralRepository;
    private final SyncOutboxDeviceRepository syncOutboxDeviceRepository;
    private final SyncAccessPayloadStoreRepository syncAccessPayloadStoreRepository;
    private final SyncAccessInboxDeviceRepository syncAccessInboxDeviceRepository;
    private final SyncAccessOutboxCentralRepository syncAccessOutboxCentralRepository;
    private final SyncHeartbeatInboxDeviceRepository syncHeartbeatInboxDeviceRepository;
    private final SyncHeartbeatPayloadStoreRepository syncHeartbeatPayloadStoreRepository;
    private final SyncHeartbeatOutboxCentralRepository syncHeartbeatOutboxCentralRepository;
    private final PayloadEncryptionKeyResolver payloadEncryptionKeyResolver;
    
    private final SyncRequestHeaderProvider syncRequestHeaderProvider;

    private final ObjectMapper objectMapper;
    
    private static final String ACCESS_LOG_SYNC = "ACCESS_LOG_SYNC";
    private static final String DEVICE_SECURITY_ALERT_SYNC = "DEVICE_SECURITY_ALERT_SYNC";
    private static final String SYNCPAYLOAD_STORE_SAVED = "SyncPayloadStore saved: payloadId={}";
	private static final String SOURCE_DEVICE_SYNC = "DEVICE_SYNC";
    private static final String CENTRAL = "CENTRAL";
    private static final String UPDATE_AEP_DEVICE_SYNC_STATUS = "UPDATE_AEP_DEVICE_SYNC_STATUS";
    private static final String DEVICE_HEARTBEAT_SYNC = "DEVICE_HEARTBEAT_SYNC";
    private static final String DEVICE_KEY_SYNC_STATUS = "DEVICE_KEY_SYNC_STATUS";
    private static final String SUCCESS_STATUS = "SUCCESS";
    private static final String IDEMPOTENT_RESPONSE = "Idempotent response: already processed";
    private static final String INBOX_NOT_FOUND = "Inbox not found for SyncId: ";
    private static final String OUTBOX_NOT_FOUND = "Outbox not found for SyncId: ";
    private static final String SYNC_INBOX_DEVICE_SAVED = "SyncInboxDevice saved: syncId={}";
    private static final String INBOX_MARKED_FAILED = "[SyncIngestionService] Inbox marked FAILED. Inbox SyncId={}";
    private static final String OUTBOX_MARKED_FAILED = "[SyncIngestionService] Outbox marked FAILED. Outbox SyncId={}";
    private static final String INBOX_MISSING_PROCESSED = "[SyncIngestionService] Inbox row missing — cannot mark PROCESSED. SyncId={}";
    private static final String INBOX_MISSING_FAILED = "[SyncIngestionService] Inbox row missing — cannot mark Failed. SyncId={}";
    private static final String OUTBOX_MISSING_SYNCED = "[SyncIngestionService] Outbox row missing — cannot mark SYNCED. SyncId={}";
    private static final String OUTBOX_MISSING_FAILED = "[SyncIngestionService] Outbox row missing — cannot mark FAILED. SyncId={}";
    private static final String INBOX_PROCESSED_UPDATE_FAILED = "[SyncIngestionService] Failed to mark inbox PROCESSED. SyncId={}";
    private static final String INBOX_FAILED_UPDATE_FAILED = "[SyncIngestionService] Failed to mark inbox FAILED. SyncId={}";
    private static final String OUTBOX_SYNCED_UPDATE_FAILED = "[SyncIngestionService] Failed to mark outbox SYNCED. SyncId={}";
    private static final String OUTBOX_FAILED_UPDATE_FAILED = "[SyncIngestionService] Failed to mark outbox FAILED. SyncId={}";

 
    @Transactional()
    public AccessLogSyncResponseDTO processAccessLogSync(AccessLogDTO request) 
    {
        String requestId = request.getRequestId();

        if (syncAccessInboxDeviceRepository.existsByRequestIdAndEntityType(requestId, ACCESS_LOG_SYNC)) {
            flowLog().info("Idempotency hit: requestId={} already processed for ACCESS_LOG_SYNC", requestId);
            return AccessLogSyncResponseDTO.builder()
                .requestId(requestId)
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage(IDEMPOTENT_RESPONSE)
                .build();
        }

        JsonNode payloadData = objectMapper.valueToTree(request);
        KeyManagement encryptionKey = resolvePayloadEncryptionKey();
        SyncAccessPayloadStore savedPayload = syncAccessPayloadStoreRepository.save(
        					SyncAccessPayloadStore.builder()
                                .payloadData(payloadData)
                                .encryptionKey(encryptionKey)
//                                .payloadRef(payloadRef)
                                .build());

        flowLog().info(SYNCPAYLOAD_STORE_SAVED,savedPayload.getPayloadId());

        SyncAccessInboxDevice savedInbox =syncAccessInboxDeviceRepository.save(
        				SyncAccessInboxDevice.builder()
                        .entityType(ACCESS_LOG_SYNC)
                        .payload(savedPayload)
                        .vendorId(request.getVendorId())
                        .requestId(request.getRequestId())
                        .syncType(SyncType.BULK)
                        .isSynced(false)
                        .processed(false)
                        .processingStatus(ProcessingStatus.RECEIVED)
                        .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                        .processedAt(null)
                        .failureReason(null)
//                        .errorMessage(errorMessage)
                        .build());

        flowLog().info(SYNC_INBOX_DEVICE_SAVED, savedInbox.getSyncId());

        return AccessLogSyncResponseDTO.builder()
                .requestId(requestId)
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage("")
                .build();
//                .flaggedRequestId(totalFlagged > 0 ? requestId : null)
//                .totalReceived(totalReceived)
//                .totalSaved(totalReceived)
//                .totalFlagged(totalFlagged)
//                .flaggedLogs(flaggedLogs)
    }
    
    @Transactional
    public AlertSyncResponseDTO processSecurityAlertSync(AlertSyncRequestDTO request) 
    {

        if (syncInboxDeviceRepository.existsByVendorIdAndTransactionIdAndEntityType(
                request.getVendorId(), request.getTransactionId(), DEVICE_SECURITY_ALERT_SYNC)) {
            flowLog().info("Idempotency hit: vendorId={} transactionId={} already received for DEVICE_SECURITY_ALERT_SYNC",
                    request.getVendorId(), request.getTransactionId());
            return AlertSyncResponseDTO.builder()
                .transactionId(request.getTransactionId())
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage(IDEMPOTENT_RESPONSE)
                .build();
        }

        JsonNode payloadData = objectMapper.valueToTree(request);

        KeyManagement encryptionKey = resolvePayloadEncryptionKey();
        
        SyncPayloadStore savedPayload = syncPayloadStoreRepository.save(
                SyncPayloadStore.builder()
                        .payloadData(payloadData)
                        .encryptionKey(encryptionKey)
//                        .payloadRef(payloadRef)
                        .build());

        SyncInboxDevice savedInbox = syncInboxDeviceRepository.save(
                SyncInboxDevice.builder()
                        .entityType(DEVICE_SECURITY_ALERT_SYNC)
                        .payload(savedPayload)
                        .vendorId(request.getVendorId())
                        .transactionId(request.getTransactionId())
                        .syncType(SyncType.SINGLE)
                        .isSynced(false)
                        .processed(false)
                        .processingStatus(ProcessingStatus.RECEIVED)
                        .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                        .errorMessage(null)
                        .build());
        
        flowLog().info(SYNC_INBOX_DEVICE_SAVED, savedInbox.getSyncId());

        flowLog().info( "processSecurityAlertSync completed: txnId={} | saved={}",
        		request.getTransactionId(), "true");
        
        return AlertSyncResponseDTO.builder()
                .transactionId(request.getTransactionId())
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage("")
//                .saved(true)
//                .flagged(flagged)
//                .flagReason(flagReason)
//                .message(flagged? "Alert received with validation issues"  : "Security Alert received successfully")
                .build();
    }
    
    @Transactional  
    public SyncInboxCentral processDeviceSync(DeviceRegisterRequestDTO request) 
    {

    try 
    	{
        if (syncInboxCentralRepository.existsByRequestIdAndEntityType(request.getRequestId(), SOURCE_DEVICE_SYNC)) {
            flowLog().info("Idempotency hit: requestId={} already processed for DEVICE_SYNC", request.getRequestId());
            return syncInboxCentralRepository.findByRequestIdAndEntityType(request.getRequestId(), SOURCE_DEVICE_SYNC).orElse(null);
        }

        JsonNode payloadData = objectMapper.valueToTree(request);
        KeyManagement encryptionKey = resolvePayloadEncryptionKey();
        SyncPayloadStore savedPayload = syncPayloadStoreRepository.save(
                SyncPayloadStore.builder()
                        .payloadData(payloadData)
                        .encryptionKey(encryptionKey)
//                        .payloadRef("DEVICE_SYNC:" + totalReceived + ":devices")
                        .build());

        flowLog().info(SYNCPAYLOAD_STORE_SAVED, savedPayload.getPayloadId());

        SyncInboxCentral savedInbox = syncInboxCentralRepository.save(
                SyncInboxCentral.builder()
                        .source("DEVICE")
                        .payload(savedPayload)
                        .vendorId(request.getVendorId())
                        .requestId(request.getRequestId())
                        .syncType(SyncType.BULK)
                        .entityType(SOURCE_DEVICE_SYNC)
                        .processingStatus(ProcessingStatus.RECEIVED)
                        .processed(true)
                        .errorMessage(null)
                        .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                        .build());

        flowLog().info("SyncInboxCentral saved: syncId={}", savedInbox.getSyncId());
        return savedInbox;

    } catch (Exception e) 
	    {
	        SyncInboxCentral errorInbox = syncInboxCentralRepository.save(
	                SyncInboxCentral.builder()
	                        .source("DEVICE")
	                        .syncType(SyncType.BULK) 
	                        .processed(false)
	                        .errorMessage(e.getMessage() != null? e.getMessage() : "Unknown error occurred")
	                        .build());
	
	        flowLog().info("Error SyncInboxCentral saved: syncId={}", errorInbox.getSyncId());
	        throw e;
	    }
    }
    
    @Transactional
    public UpdateDeviceStatusResponseDTO processUpdateDeviceSyncStatus(UpdateDeviceStatusRequestDTO request) 
    {
        if (syncInboxDeviceRepository.existsByRequestIdAndEntityType(request.getRequestId(), UPDATE_AEP_DEVICE_SYNC_STATUS)) {
            flowLog().info("Idempotency hit: requestId={} already processed for UPDATE_AEP_DEVICE_SYNC_STATUS", request.getRequestId());
            return UpdateDeviceStatusResponseDTO.builder()
                .requestId(request.getRequestId())
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage(IDEMPOTENT_RESPONSE)
                .build();
        }

        JsonNode payloadData = objectMapper.valueToTree(request);

        KeyManagement encryptionKey = resolvePayloadEncryptionKey();
        
        SyncPayloadStore savedPayload = syncPayloadStoreRepository.save(
                SyncPayloadStore.builder()
                        .payloadData(payloadData)
                        .encryptionKey(encryptionKey)
                        .build());

        SyncInboxDevice savedInbox = syncInboxDeviceRepository.save(
                SyncInboxDevice.builder()
                        .entityType(UPDATE_AEP_DEVICE_SYNC_STATUS)
                        .payload(savedPayload)
                        .vendorId(request.getVendorId())
                        .requestId(request.getRequestId())
                        .syncType(SyncType.BULK)
                        .isSynced(false)
                        .processed(false)
                        .processingStatus(ProcessingStatus.RECEIVED)
                        .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                        .errorMessage(null)
                        .build());
        
        flowLog().info(SYNC_INBOX_DEVICE_SAVED, savedInbox.getSyncId());
        
        flowLog().info("processUpdateDeviceSyncStatus completed. requestId={}",
                request.getRequestId());
        
        return UpdateDeviceStatusResponseDTO.builder()
                .requestId(request.getRequestId())
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage("")
                .build();
    }
    @Transactional
    public DeviceHeartBeatResponseDTO processDeviceHeartBeat(DeviceHeartBeatRequestDTO request) {

        JsonNode payloadData = objectMapper.valueToTree(request);
        KeyManagement encryptionKey = resolvePayloadEncryptionKey();
        SyncHeartbeatPayloadStore savedPayload = syncHeartbeatPayloadStoreRepository.save(
        		SyncHeartbeatPayloadStore.builder()
                        .payloadData(payloadData)
                        .encryptionKey(encryptionKey)
                        .build());

        SyncHeartbeatInboxDevice savedInbox = syncHeartbeatInboxDeviceRepository.save(
        		SyncHeartbeatInboxDevice.builder()
                        .entityType(DEVICE_HEARTBEAT_SYNC)
                        .payload(savedPayload)
                        .vendorId(request.getVendorId())
                        .syncType(SyncType.SINGLE)
                        .isSynced(false)
                        .processed(false)
                        .processingStatus(ProcessingStatus.RECEIVED)
                        .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                        .errorMessage(null)
                        .build());

        LogContext.bindRequestId("HB-S" + savedInbox.getSyncId());
        flowLog().info("Heartbeat request saved. syncId={} vendorId={}", savedInbox.getSyncId(), request.getVendorId());

        return DeviceHeartBeatResponseDTO.builder()
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage("")
                .build();
    }
    
    @Transactional
    public SetDeviceKeySyncStatusResponseDTO processSetDeviceKeySyncStatus(SetDeviceKeySyncStatusRequestDTO request) 
    {
        if (syncInboxDeviceRepository.existsByRequestIdAndEntityType(request.getRequestId(), DEVICE_KEY_SYNC_STATUS)) {
            flowLog().info("Idempotency hit: requestId={} already processed for DEVICE_KEY_SYNC_STATUS", request.getRequestId());
            return SetDeviceKeySyncStatusResponseDTO.builder()
                .requestId(request.getRequestId())
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage(IDEMPOTENT_RESPONSE)
                .build();
        }

        JsonNode payloadData = objectMapper.valueToTree(request);
        KeyManagement encryptionKey = resolvePayloadEncryptionKey();
        SyncPayloadStore savedPayload = syncPayloadStoreRepository.save(
                		 SyncPayloadStore.builder()
                        .payloadData(payloadData)
                        .encryptionKey(encryptionKey)
                        .build());

        SyncInboxDevice savedInbox = syncInboxDeviceRepository.save(
                SyncInboxDevice.builder()
                        .entityType(DEVICE_KEY_SYNC_STATUS)
                        .payload(savedPayload)
                        .vendorId(request.getVendorId())
                        .requestId(request.getRequestId())
                        .syncType(SyncType.BULK)
                        .isSynced(false)
                        .processed(false)
                        .processingStatus(ProcessingStatus.RECEIVED)
                        .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                        .errorMessage(null)
                        .build());

        flowLog().info("Device key sync request saved. syncId={}", savedInbox.getSyncId());

        return SetDeviceKeySyncStatusResponseDTO.builder()
                .requestId(request.getRequestId())
                .status(SUCCESS_STATUS)
                .errorCode("")
                .errorMessage("")
                .build();
    }
    
   //Indrajs methods  
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public SyncInboxCentral savePayloadAndInbox(Object request, SyncType syncType, String requestId, String vendorId, String entityType) {
    	KeyManagement encryptionKey = resolvePayloadEncryptionKey();
    	SyncPayloadStore payloadStore = SyncPayloadStore.builder()             
                .payloadData(objectMapper.valueToTree(request))
                .encryptionKey(encryptionKey)
                .build();
        payloadStore = syncPayloadStoreRepository.save(payloadStore);
        flowLog().info("Payload stored successfully. PayloadId: {}", payloadStore.getPayloadId());
        
        SyncInboxCentral inboxEntry = SyncInboxCentral.builder()
                .source(CENTRAL)
                .requestId(requestId)
                .vendorId(vendorId)
                .payload(payloadStore)
                .syncType(syncType)
                .entityType(entityType)
                .processingStatus(ProcessingStatus.RECEIVED)
                .processed(true)
                .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                .isSynced(false)
                .build();
        inboxEntry = syncInboxCentralRepository.save(inboxEntry);
        flowLog().info("Inbox entry created. SyncId: {}", inboxEntry.getSyncId());

        return inboxEntry;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(SyncInboxCentral inboxEntry, String reason) {
        if (inboxEntry == null) return;
        inboxEntry.setProcessed(false);
        inboxEntry.setErrorMessage(reason);
        syncInboxCentralRepository.save(inboxEntry);
        flowLog().warn("SyncInboxCentral marked failed: syncId={} | reason={}",
                inboxEntry.getSyncId(), reason);
    }

    //New Methods for access
    
    @Transactional
    public void markDeviceInboxProcessed(Long syncId) {
        try {
            SyncInboxDevice inbox = syncInboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            INBOX_NOT_FOUND + syncId));
            inbox.setProcessingStatus(ProcessingStatus.PROCESSED);
            inbox.setSynced(true);
            inbox.setProcessed(true);
            inbox.setFailureReason(null);
            inbox.setProcessedAt(LocalDateTime.now(ZoneId.systemDefault()));
            syncInboxDeviceRepository.save(inbox);
            flowLog().info("[SyncIngestionService] Inbox marked PROCESSED. Inbox SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(INBOX_MISSING_PROCESSED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_PROCESSED_UPDATE_FAILED, syncId, ex);
        }
    }

    @Transactional
    public void markDeviceInboxFailed(Long syncId, String errorMessage) {
        try {
            SyncInboxDevice inbox = syncInboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            INBOX_NOT_FOUND + syncId));
            inbox.setProcessingStatus(ProcessingStatus.FAILED);
            inbox.setSynced(false);
            inbox.setProcessed(false);
            inbox.setFailureReason(errorMessage);
            inbox.setProcessedAt(LocalDateTime.now(ZoneId.systemDefault()));
            syncInboxDeviceRepository.save(inbox);
            flowLog().info(INBOX_MARKED_FAILED, syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(INBOX_MISSING_FAILED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }

    @Transactional
    public void markCentralOutboxSuccess(Long syncId) {
        try {
            SyncOutboxCentral outbox = syncOutboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
            outbox.setStatus(SyncStatus.SYNCED);
            outbox.setProcessed(true);
            outbox.setErrorMessage(null);
            syncOutboxCentralRepository.save(outbox);
            flowLog().info("[SyncIngestionService] Outbox marked SYNCED. Outbox SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(OUTBOX_MISSING_SYNCED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(OUTBOX_SYNCED_UPDATE_FAILED, syncId, ex);
        }
    }

    @Transactional
    public void markCentralOutboxFailed(Long syncId, String errorMessage) {
        try {
            SyncOutboxCentral outbox = syncOutboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
            outbox.setStatus(SyncStatus.FAILED);
            outbox.setProcessed(false);
            outbox.setErrorMessage(errorMessage);
            syncOutboxCentralRepository.save(outbox);
            flowLog().info(OUTBOX_MARKED_FAILED, syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(OUTBOX_MISSING_FAILED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(OUTBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }
    
    @Transactional
    public void markDeviceOutboxProcessing(Long syncId) {
        try {
        	SyncOutboxDevice outbox = syncOutboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
        	outbox.setStatus(DeviceSyncStatus.PUSHED);
        	syncOutboxDeviceRepository.save(outbox);
            flowLog().info("[SyncIngestionService] Outbox marked PUSHED. SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error("[SyncIngestionService] Outbox row missing — cannot mark PROCESSED. SyncId={}", syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_PROCESSED_UPDATE_FAILED, syncId, ex);
        }
    }
    @Transactional
    public void markCentralInboxProcessed(Long syncId) {
        try {
            SyncInboxCentral inbox = syncInboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            INBOX_NOT_FOUND + syncId));
            inbox.setProcessingStatus(ProcessingStatus.PROCESSED);
            inbox.setSynced(true);
            inbox.setProcessed(true);
            inbox.setProcessedAt(LocalDateTime.now(ZoneId.systemDefault()));
            syncInboxCentralRepository.save(inbox);
            flowLog().info("[SyncIngestionService] Inbox marked PROCESSED. SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(INBOX_MISSING_PROCESSED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_PROCESSED_UPDATE_FAILED, syncId, ex);
        }
    }
    
    @Transactional
    public void markCentralInboxFailed(Long syncId, String errorMessage) {
        try {
            SyncInboxCentral inbox = syncInboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            INBOX_NOT_FOUND + syncId));
            inbox.setProcessingStatus(ProcessingStatus.FAILED);
            inbox.setSynced(false);
            inbox.setProcessed(false);
            inbox.setErrorMessage(errorMessage);
            syncInboxCentralRepository.save(inbox);
            flowLog().info("[SyncIngestionService] Inbox marked FAILED. SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error("[SyncIngestionService] Inbox row missing — cannot mark FAILED. SyncId={}", syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }
    @Transactional
    public void markDeviceOutboxSuccess(Long syncId) {
        try {
            SyncOutboxDevice outbox = syncOutboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
            outbox.setStatus(DeviceSyncStatus.SUCCESS);
            outbox.setProcessed(true);
            outbox.setConfirmedAt(LocalDateTime.now(ZoneId.systemDefault()));
            syncOutboxDeviceRepository.save(outbox);
            flowLog().info("[SyncIngestionService] Outbox marked SYNCED. SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(OUTBOX_MISSING_SYNCED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(OUTBOX_SYNCED_UPDATE_FAILED, syncId, ex);
        }
    }
    @Transactional
    public void markDeviceOutboxFailed(Long syncId, String errorMessage) {
        try {
            SyncOutboxDevice outbox = syncOutboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
            outbox.setStatus(DeviceSyncStatus.FAILED);
            outbox.setProcessed(false);
            outbox.setErrorMessage(errorMessage);
            syncOutboxDeviceRepository.save(outbox);
            flowLog().info("[SyncIngestionService] Outbox marked FAILED. SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(OUTBOX_MISSING_FAILED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(OUTBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }
    
    @Transactional
    public void markAccessDeviceInboxProcessed(Long syncId) {
        try {
            SyncAccessInboxDevice inbox = syncAccessInboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Access Inbox not found for SyncId: " + syncId));

            inbox.setProcessingStatus(ProcessingStatus.PROCESSED);
            inbox.setSynced(true);
            inbox.setProcessed(true);
            inbox.setFailureReason(null);
            inbox.setProcessedAt(LocalDateTime.now(ZoneId.systemDefault()));

            syncAccessInboxDeviceRepository.save(inbox);

            flowLog().info("[SyncIngestionService] Access Inbox marked PROCESSED. Inbox SyncId={}", syncId);

        } catch (IllegalStateException ex) {
            flowLog().error("[SyncIngestionService] Access Inbox row missing — cannot mark PROCESSED. SyncId={}", syncId, ex);

        } catch (Exception ex) {
            flowLog().warn("[SyncIngestionService] Failed to mark Access Inbox PROCESSED. SyncId={}", syncId, ex);
        }
    }
    
    @Transactional
    public void markAccessCentralOutboxSuccess(Long syncId) {
        try {
            SyncAccessOutboxCentral outbox =
                    syncAccessOutboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Access Outbox not found for SyncId: " + syncId));

            outbox.setStatus(SyncStatus.SYNCED);
            outbox.setProcessed(true);
            outbox.setErrorMessage(null);

            syncAccessOutboxCentralRepository.save(outbox);

            flowLog().info("[SyncIngestionService] Access Outbox marked SYNCED. Outbox SyncId={}", syncId);

        } catch (IllegalStateException ex) {
            flowLog().error("[SyncIngestionService] Access Outbox row missing. SyncId={}", syncId, ex);
        } catch (Exception ex) {
            flowLog().warn("[SyncIngestionService] Failed to mark Access Outbox SYNCED. SyncId={}", syncId, ex);
        }
    }
    @Transactional
    public void markAccessDeviceInboxFailed(Long syncId, String errorMessage) {
        try {
            SyncAccessInboxDevice inbox = syncAccessInboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            INBOX_NOT_FOUND + syncId));
            inbox.setProcessingStatus(ProcessingStatus.FAILED);
            inbox.setSynced(false);
            inbox.setProcessed(false);
            inbox.setFailureReason(errorMessage);
            inbox.setProcessedAt(LocalDateTime.now(ZoneId.systemDefault()));
            syncAccessInboxDeviceRepository.save(inbox);
            flowLog().info(INBOX_MARKED_FAILED, syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(INBOX_MISSING_FAILED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }
    
    @Transactional
    public void markAccessCentralOutboxFailed(Long syncId, String errorMessage) {
        try {
            SyncAccessOutboxCentral outbox = syncAccessOutboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
            outbox.setStatus(SyncStatus.FAILED);
            outbox.setProcessed(false);
            outbox.setErrorMessage(errorMessage);
            syncAccessOutboxCentralRepository.save(outbox);
            flowLog().info(OUTBOX_MARKED_FAILED, syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(OUTBOX_MISSING_FAILED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(OUTBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }
    
    @Transactional
    public void markHeartBeatDeviceInboxProcessed(Long syncId) {
        try {
            SyncHeartbeatInboxDevice inbox = syncHeartbeatInboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            INBOX_NOT_FOUND + syncId));
            inbox.setProcessingStatus(ProcessingStatus.PROCESSED);
            inbox.setSynced(true);
            inbox.setProcessed(true);
            inbox.setFailureReason(null);
            inbox.setProcessedAt(LocalDateTime.now(ZoneId.systemDefault()));
            syncHeartbeatInboxDeviceRepository.save(inbox);
            flowLog().info("[SyncIngestionService] Inbox marked PROCESSED. Inbox SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(INBOX_MISSING_PROCESSED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_PROCESSED_UPDATE_FAILED, syncId, ex);
        }
    }

    @Transactional
    public void markHeartBeatDeviceInboxFailed(Long syncId, String errorMessage) {
        try {
            SyncHeartbeatInboxDevice inbox = syncHeartbeatInboxDeviceRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            INBOX_NOT_FOUND + syncId));
            inbox.setProcessingStatus(ProcessingStatus.FAILED);
            inbox.setSynced(false);
            inbox.setProcessed(false);
            inbox.setFailureReason(errorMessage);
            inbox.setProcessedAt(LocalDateTime.now(ZoneId.systemDefault()));
            syncHeartbeatInboxDeviceRepository.save(inbox);
            flowLog().info(INBOX_MARKED_FAILED, syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(INBOX_MISSING_FAILED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(INBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }

    @Transactional
    public void markHeartBeatCentralOutboxSuccess(Long syncId) {
        try {
            SyncHeartbeatOutboxCentral outbox = syncHeartbeatOutboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
            outbox.setStatus(SyncStatus.SYNCED);
            outbox.setProcessed(true);
            outbox.setErrorMessage(null);
            syncHeartbeatOutboxCentralRepository.save(outbox);
            flowLog().info("[SyncIngestionService] Outbox marked SYNCED. Outbox SyncId={}", syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(OUTBOX_MISSING_SYNCED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(OUTBOX_SYNCED_UPDATE_FAILED, syncId, ex);
        }
    }

    @Transactional
    public void markHeartBeatCentralOutboxFailed(Long syncId, String errorMessage) {
        try {
            SyncHeartbeatOutboxCentral outbox = syncHeartbeatOutboxCentralRepository.findById(syncId)
                    .orElseThrow(() -> new IllegalStateException(
                            OUTBOX_NOT_FOUND + syncId));
            outbox.setStatus(SyncStatus.FAILED);
            outbox.setProcessed(false);
            outbox.setErrorMessage(errorMessage);
            syncHeartbeatOutboxCentralRepository.save(outbox);
            flowLog().info(OUTBOX_MARKED_FAILED, syncId);
        } catch (IllegalStateException ex) {
            flowLog().error(OUTBOX_MISSING_FAILED, syncId, ex);
        } catch (Exception ex) {
            flowLog().warn(OUTBOX_FAILED_UPDATE_FAILED, syncId, ex);
        }
    }
    
    private KeyManagement resolvePayloadEncryptionKey() {
        String secretKeyVersion =
                syncRequestHeaderProvider.getSecretKeyVersion();

        KeySource verifiedSource =
                syncRequestHeaderProvider.getVerifiedKeySource();

        String verifiedVendorCode =
                syncRequestHeaderProvider.getVerifiedVendorCode();

        return payloadEncryptionKeyResolver.resolve(
                verifiedSource,
                verifiedVendorCode,
                secretKeyVersion
        );
    }

    // syncAirportDetails: Central -> local server. Stored like AEP data; AirportSyncScheduler forwards it to the vendor.
    private static final String AIRPORT_DETAILS_SYNC = "AIRPORT_DETAILS_SYNC";

    @Transactional
    public SyncInboxCentral processAirportDetailsSync(AirportSyncRequestDTO request) {

        if (syncInboxCentralRepository.existsByRequestIdAndEntityType(request.getRequestId(), AIRPORT_DETAILS_SYNC)) {
            flowLog().info("Idempotency hit: requestId={} already received for AIRPORT_DETAILS_SYNC", request.getRequestId());
            return syncInboxCentralRepository.findByRequestIdAndEntityType(request.getRequestId(), AIRPORT_DETAILS_SYNC).orElse(null);
        }

        KeyManagement encryptionKey = resolvePayloadEncryptionKey();
        SyncPayloadStore payloadStore = syncPayloadStoreRepository.save(
                SyncPayloadStore.builder()
                        .payloadData(objectMapper.valueToTree(request))
                        .encryptionKey(encryptionKey)
                        .build());
        flowLog().info(SYNCPAYLOAD_STORE_SAVED, payloadStore.getPayloadId());

        SyncInboxCentral inboxEntry = syncInboxCentralRepository.save(
                SyncInboxCentral.builder()
                        .source(CENTRAL)
                        .requestId(request.getRequestId())
                        .payload(payloadStore)
                        .syncType(SyncType.SINGLE)
                        .entityType(AIRPORT_DETAILS_SYNC)
                        .processingStatus(ProcessingStatus.RECEIVED)
                        .processed(true)
                        .receivedAt(LocalDateTime.now(ZoneId.systemDefault()))
                        .isSynced(false)
                        .build());
        flowLog().info("SyncInboxCentral saved: syncId={}", inboxEntry.getSyncId());

        return inboxEntry;
    }
}