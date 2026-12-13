package com.dgca.bcas.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dgca.bcas.entity.sync.SyncPayloadStore;

public interface SyncPayloadStoreRepository extends JpaRepository<SyncPayloadStore, Long> {

    // Retention cleanup: a payload is deleted only when no inbox or outbox row points to it any more.
    // This payload table is shared by four tables, so all four are checked.
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            DELETE FROM SyncPayloadStore p
            WHERE p.payloadId IN :payloadIds
              AND NOT EXISTS (SELECT 1 FROM SyncInboxCentral i WHERE i.payload.payloadId = p.payloadId)
              AND NOT EXISTS (SELECT 1 FROM SyncOutboxDevice o WHERE o.payload.payloadId = p.payloadId)
              AND NOT EXISTS (SELECT 1 FROM SyncInboxDevice di WHERE di.payload.payloadId = p.payloadId)
              AND NOT EXISTS (SELECT 1 FROM SyncOutboxCentral co WHERE co.payload.payloadId = p.payloadId)
            """)
    int deleteUnreferencedByPayloadIds(@Param("payloadIds") List<Long> payloadIds);
}
