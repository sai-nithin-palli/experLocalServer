package com.dgca.bcas.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dgca.bcas.entity.sync.SyncOutboxDevice;

public interface SyncOutboxDeviceRepository extends JpaRepository<SyncOutboxDevice, Long> {
	Optional<SyncOutboxDevice> findByEntityIdAndEntityType(Long entityId, String entityType);

    // Retention cleanup: ids of outbox rows created before the cutoff.
    @Query("SELECT o.syncId FROM SyncOutboxDevice o WHERE o.createdAt < :cutoff ORDER BY o.syncId ASC")
    List<Long> findSyncIdsCreatedBefore(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM SyncOutboxDevice o WHERE o.syncId IN :syncIds")
    int deleteBySyncIds(@Param("syncIds") List<Long> syncIds);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM SyncOutboxDevice o WHERE o.payload.payloadId IN :payloadIds")
    int deleteByPayloadIds(@Param("payloadIds") List<Long> payloadIds);
}
