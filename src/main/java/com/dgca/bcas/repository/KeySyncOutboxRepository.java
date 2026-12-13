package com.dgca.bcas.repository;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dgca.bcas.entity.sync.KeySyncOutbox;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.enums.KeySyncStatus;
import com.dgca.bcas.enums.KeyType;

public interface KeySyncOutboxRepository
        extends JpaRepository<KeySyncOutbox, Long> {

    @Query("""
            SELECT outbox
              FROM KeySyncOutbox outbox
              JOIN FETCH outbox.key
             WHERE outbox.destination = :destination
               AND outbox.syncStatus = :syncStatus
               AND outbox.key.source = :source
               AND outbox.key.keyType = :keyType
             ORDER BY outbox.syncId DESC
            """)
    List<KeySyncOutbox> findLatestSyncedForDestination(
            @Param("source") KeySource source,
            @Param("keyType") KeyType keyType,
            @Param("destination") KeySource destination,
            @Param("syncStatus") KeySyncStatus syncStatus,
            Pageable pageable
    );

    boolean existsByKeyKeyIdAndDestinationAndSyncStatus(
            Long keyId,
            KeySource destination,
            KeySyncStatus syncStatus
    );

    @Query("""
            SELECT outbox
              FROM KeySyncOutbox outbox
              JOIN FETCH outbox.key
             WHERE outbox.syncStatus = :status
               AND outbox.createdAt <= :cutoff
               AND outbox.syncId > :afterSyncId
             ORDER BY outbox.syncId ASC
            """)
    List<KeySyncOutbox> fetchByStatus(
            @Param("status") KeySyncStatus status,
            @Param("cutoff") LocalDateTime cutoff,
            @Param("afterSyncId") Long afterSyncId,
            Pageable pageable
    );
}
