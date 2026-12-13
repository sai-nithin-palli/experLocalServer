package com.dgca.bcas.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.dgca.bcas.entity.master.KeyManagement;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeyType;

@Repository
public interface KeyManagementRepository extends JpaRepository<KeyManagement, Long> {

    Optional<KeyManagement> findBySourceAndVendorCodeAndKeyVersionAndKeyType(
            KeySource source,
            String vendorCode,
            String keyVersion,
            KeyType keyType);

    // BCAS's own signing key - no header carries its version, so take the latest of that type.
    Optional<KeyManagement> findFirstBySourceAndVendorCodeAndKeyTypeOrderByKeyIdDesc(
            KeySource source,
            String vendorCode,
            KeyType keyType);
            
    @org.springframework.data.jpa.repository.Query("SELECT DISTINCT km.vendorCode FROM KeyManagement km WHERE km.source = :source AND km.vendorCode != 'NA'")
    java.util.List<String> findDistinctVendorCodesBySource(@org.springframework.data.repository.query.Param("source") KeySource source);
}
