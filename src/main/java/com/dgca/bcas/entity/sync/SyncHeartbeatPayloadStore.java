package com.dgca.bcas.entity.sync;

import java.time.LocalDateTime;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.Type;

import com.dgca.bcas.audit.BaseEntity;
import com.dgca.bcas.converter.StorageTypeConverter;
import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.enums.StorageType;
import com.fasterxml.jackson.databind.JsonNode;

import io.hypersistence.utils.hibernate.type.json.JsonBinaryType;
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
@Table(name = "sync_heartbeat_payload_store")
@SuperBuilder
@Data
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class SyncHeartbeatPayloadStore extends BaseEntity {

    @Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "payload_id", nullable = false)
    private Long payloadId;

    @Convert(converter = StorageTypeConverter.class)
    @Column(name = "storage_type", columnDefinition = "INTEGER")
    private StorageType storageType;

    @Type(JsonBinaryType.class)
    @Column(name = "payload_data", columnDefinition = "jsonb")
    private JsonNode payloadData;

    @Column(name = "payload_ref", columnDefinition = "TEXT")
    private String payloadRef;

    @CreationTimestamp
    @Column(name = "stored_at", nullable = false)
    private LocalDateTime storedAt;
    
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(
            name = "encryption_key_id",
            nullable = false //old rows may effect
    )
    private KeyManagement encryptionKey;
}
