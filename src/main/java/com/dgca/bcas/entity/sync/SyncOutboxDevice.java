package com.dgca.bcas.entity.sync;

import java.time.LocalDateTime;

import com.dgca.bcas.audit.BaseEntity;
import com.dgca.bcas.converter.DeviceSyncStatusConverter;
import com.dgca.bcas.converter.SyncTypeConverter;
import com.dgca.bcas.enums.DeviceSyncStatus;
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
@Table(name = "sync_outbox_device")
@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class SyncOutboxDevice extends BaseEntity 
{
	 @Id
	 @GeneratedValue(strategy = GenerationType.IDENTITY)    
	 @Column(name = "sync_id", nullable = false)
	 private Long syncId;

    @Column(name = "entity_type", length = 50)
    private String entityType;

    @Column(name = "entity_id")
    private Long entityId;         //changed from UUID to Long

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "payload_id")
    private SyncPayloadStore payload;

    @Convert(converter = SyncTypeConverter.class)
    @Column(name = "sync_type", nullable = false, columnDefinition = "INTEGER")
    private SyncType syncType;

    @Convert(converter = DeviceSyncStatusConverter.class)
    @Column(name = "status", columnDefinition = "INTEGER")
    private DeviceSyncStatus status;
    
    @Column(name = "processed", nullable = false)
    private boolean processed;           //new

    @Column(name = "retry_count")
    private Integer retryCount;

    @Column(name = "pushed_at")
    private LocalDateTime pushedAt;

    @Column(name = "confirmed_at")
    private LocalDateTime confirmedAt;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;
    
    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

}
