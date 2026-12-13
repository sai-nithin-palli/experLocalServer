package com.dgca.bcas.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.dgca.bcas.dto.request.AlertSyncRequestDTO;
import com.dgca.bcas.dto.response.AlertSyncResponseDTO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class SecurityAlertSyncService 
{
  private final SyncIngestionService syncIngestionService;
	    
    @Value("${central.server.security-alert.url}")
    private String centralAlertSyncApi;
    
    public AlertSyncResponseDTO processSecurityAlertSync(AlertSyncRequestDTO request) 
    {
    	return syncIngestionService.processSecurityAlertSync(request);
    	
    }
    
    

  
}