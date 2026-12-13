package com.dgca.bcas.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.dgca.bcas.entity.sync.SyncOutboxCentral;

@Repository
public interface SyncOutboxCentralRepository extends JpaRepository<SyncOutboxCentral, Long> {
	
}
