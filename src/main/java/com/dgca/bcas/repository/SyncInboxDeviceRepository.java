package com.dgca.bcas.repository;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dgca.bcas.entity.sync.SyncInboxDevice;
import com.dgca.bcas.enums.ProcessingStatus;

public interface SyncInboxDeviceRepository extends JpaRepository<SyncInboxDevice, Long> {

    boolean existsByRequestIdAndEntityType(String requestId, String entityType);

    @Query("""
            SELECT s
            FROM SyncInboxDevice s
            JOIN FETCH s.payload p
            JOIN FETCH p.encryptionKey
            WHERE s.isSynced = :unsyncedLogStatus
              AND s.processingStatus = :status
              AND s.entityType = :entityType
              AND s.receivedAt <= :cutoff
              AND s.syncId > :afterSyncId
            ORDER BY s.syncId ASC
            """)
    List<SyncInboxDevice> fetchByStatusAndEntityType(
    		@Param("unsyncedLogStatus") Boolean unsyncedLogStatus,
            @Param("status") ProcessingStatus status,
            @Param("entityType") String entityType,
            @Param("cutoff") LocalDateTime cutoff,
            @Param("afterSyncId") Long afterSyncId,
            Pageable pageable
    );

    boolean existsByVendorIdAndTransactionIdAndEntityType(String vendorId, String transactionId, String entityType);
	
//	@Query("""
//		    SELECT s
//		    FROM SyncInboxDevice s
//		    JOIN FETCH s.payload
//		    WHERE s.isSynced = :unsyncedLogStatus
//		      AND s.entityType = :entityType
//		      AND s.receivedAt <= :cutoff
//		    ORDER BY s.receivedAt ASC
//		""")
//		List<SyncInboxDevice> fetchPendingAccessLogs(
//				@Param("unsyncedLogStatus") Boolean unsyncedLogStatus,
//		        @Param("entityType") String entityType,
//		        @Param("cutoff") LocalDateTime cutoff,
//		        Pageable pageable
//		);
	
//	@Query("""
//		    SELECT s
//		    FROM SyncInboxDevice s
//		    JOIN FETCH s.payload
//		    WHERE s.isSynced = false
//		      AND s.entityType = :entityType
//		      AND s.retryCount < :maxRetry
//		      AND (
//		            s.lastAttemptedAt IS NULL
//		            OR s.lastAttemptedAt < :schedulerStartTime
//		          )
//		      AND s.receivedAt <= :schedulerStartTime
//		    ORDER BY s.receivedAt ASC
//		""")
//		List<SyncInboxDevice> fetchPendingAccessLogs(
//		        @Param("entityType") String entityType,
//		        @Param("schedulerStartTime") LocalDateTime schedulerStartTime,
//		        @Param("maxRetry") Integer maxRetry,
//		        Pageable pageable
//		);
	
}
