package com.dgca.bcas.entity.sync;

import java.time.LocalDateTime;

import com.dgca.bcas.audit.BaseEntity;
import com.dgca.bcas.converter.ProcessingStatusConverter;
import com.dgca.bcas.converter.SyncTypeConverter;
import com.dgca.bcas.enums.ProcessingStatus;
import com.dgca.bcas.enums.SyncType;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Entity
@Table(name = "sync_inbox_device", uniqueConstraints = {
    @jakarta.persistence.UniqueConstraint(columnNames = {"request_id", "entity_type"})
})
@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class SyncInboxDevice extends BaseEntity
{
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY) //changed from UUID to Long
    @Column(name = "sync_id", nullable = false)
    private Long syncId;

    @Column(name = "entity_type", length = 50,nullable = false)
    private String entityType;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "payload_id")
    private SyncPayloadStore payload;

    @Convert(converter = SyncTypeConverter.class)
    @Column(name = "sync_type", nullable = false, columnDefinition = "INTEGER")
    private SyncType syncType;

    @Column(name = "processed", nullable = false)
    private boolean processed;

    @Convert(converter = ProcessingStatusConverter.class)
    @Column(name = "processing_status", columnDefinition = "INTEGER")
    private ProcessingStatus processingStatus;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    @Column(name = "received_at", nullable = false)
    private LocalDateTime receivedAt;

    @Column(name = "processed_at")
    private LocalDateTime processedAt;
    
    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;
    
    @Column(name = "is_synced", nullable = false)
    private boolean isSynced;
    
    @Column(name = "vendor_id")
    private String vendorId;
    
    @Column(name = "transaction_id")
    private String transactionId;
    
    @Column(name = "request_id")
    private String requestId;

}