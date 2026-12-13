package com.dgca.bcas.entity.master;

import com.dgca.bcas.audit.BaseEntity;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Entity
@Table(
    name = "key_management",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_key_management_source_vendor_version_key_type",
        columnNames = {"source", "vendor_code", "key_version", "key_type"}
    )
)
@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class KeyManagement extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "key_id", nullable = false)
    private Long keyId;

    @Column(name = "source", nullable = false, length = 50)
    private KeySource source;

    @Column(name = "vendor_code", nullable = false, length = 50)
    private String vendorCode;

    @Column(name = "key_version", nullable = false)
    private String keyVersion;

    @Column(name = "key_type", nullable = false, length = 20)
    private KeyType keyType;

    // Key ALGORITHM for KeyFactory (RSA / EC) - NOT the signing algorithm.
    // Signing algorithm (e.g. SHA256withRSA) still travels via X-Signing-Algorithm header / signature.algorithm property.
    @Column(name = "algorithm", nullable = false, length = 50)
    private String algorithm;

    @Column(name = "key_value", nullable = true, columnDefinition = "TEXT")
    private String keyValue;

}