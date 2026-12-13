package com.dgca.bcas.repository;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dgca.bcas.entity.sync.SyncInboxCentral;
import com.dgca.bcas.enums.ProcessingStatus;

public interface SyncInboxCentralRepository extends JpaRepository<SyncInboxCentral, Long> {

    boolean existsByRequestIdAndEntityType(String requestId, String entityType);
    java.util.Optional<SyncInboxCentral> findByRequestIdAndEntityType(String requestId, String entityType);
    
	@Query("""
			SELECT s
			FROM SyncInboxCentral s
			JOIN FETCH s.payload p
			JOIN FETCH p.encryptionKey
			WHERE s.isSynced = :unsyncedLogStatus
			  AND s.processingStatus = :status
			  AND s.entityType = :entityType
			  AND s.receivedAt <= :cutoff
			  AND s.syncId > :afterSyncId
			ORDER BY s.syncId ASC
			""")
			List<SyncInboxCentral> fetchByStatusAndEntityType(
			    @Param("unsyncedLogStatus") boolean unsyncedLogStatus,
			    @Param("status") ProcessingStatus status,
			    @Param("entityType") String entityType,
			    @Param("cutoff") LocalDateTime cutoff,
			    @Param("afterSyncId") Long afterSyncId,
			    Pageable pageable
			);

    // Retention cleanup: ids of synced inbox rows received before the cutoff.
    @Query("SELECT s.syncId FROM SyncInboxCentral s WHERE s.isSynced = true AND s.receivedAt < :cutoff ORDER BY s.syncId ASC")
    List<Long> findSyncedSyncIdsReceivedBefore(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);

    @Query("SELECT DISTINCT s.payload.payloadId FROM SyncInboxCentral s WHERE s.syncId IN :syncIds")
    List<Long> findPayloadIdsBySyncIds(@Param("syncIds") List<Long> syncIds);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM SyncInboxCentral s WHERE s.syncId IN :syncIds")
    int deleteBySyncIds(@Param("syncIds") List<Long> syncIds);
}
