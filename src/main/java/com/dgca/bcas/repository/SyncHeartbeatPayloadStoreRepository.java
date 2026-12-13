package com.dgca.bcas.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dgca.bcas.entity.sync.SyncHeartbeatPayloadStore;


public interface SyncHeartbeatPayloadStoreRepository extends JpaRepository<SyncHeartbeatPayloadStore, Long> {

    // Retention cleanup: a payload is deleted only when no inbox or outbox row points to it any more.
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            DELETE FROM SyncHeartbeatPayloadStore p
            WHERE p.payloadId IN :payloadIds
              AND NOT EXISTS (SELECT 1 FROM SyncHeartbeatInboxDevice i WHERE i.payload.payloadId = p.payloadId)
              AND NOT EXISTS (SELECT 1 FROM SyncHeartbeatOutboxCentral o WHERE o.payload.payloadId = p.payloadId)
            """)
    int deleteUnreferencedByPayloadIds(@Param("payloadIds") List<Long> payloadIds);
}
