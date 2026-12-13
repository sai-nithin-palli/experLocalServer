package com.dgca.bcas.repository;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.dgca.bcas.entity.sync.SyncHeartbeatOutboxCentral;

@Repository
public interface SyncHeartbeatOutboxCentralRepository extends JpaRepository<SyncHeartbeatOutboxCentral, Long> {

    // Retention cleanup: ids of outbox rows created before the cutoff.
    @Query("SELECT o.syncId FROM SyncHeartbeatOutboxCentral o WHERE o.createdAt < :cutoff ORDER BY o.syncId ASC")
    List<Long> findSyncIdsCreatedBefore(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM SyncHeartbeatOutboxCentral o WHERE o.syncId IN :syncIds")
    int deleteBySyncIds(@Param("syncIds") List<Long> syncIds);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM SyncHeartbeatOutboxCentral o WHERE o.payload.payloadId IN :payloadIds")
    int deleteByPayloadIds(@Param("payloadIds") List<Long> payloadIds);
}
