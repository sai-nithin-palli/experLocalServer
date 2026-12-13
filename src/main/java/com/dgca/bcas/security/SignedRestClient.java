package com.dgca.bcas.security;

import static com.dgca.bcas.constants.HttpHeaderConstants.AIRPORT_CODE;
import static com.dgca.bcas.constants.HttpHeaderConstants.KEY_VERSION;
import static com.dgca.bcas.constants.HttpHeaderConstants.SECRET_KEY_VERSION;
import static com.dgca.bcas.constants.HttpHeaderConstants.SIGNATURE;
import static com.dgca.bcas.constants.HttpHeaderConstants.SIGNING_ALGORITHM;
import static com.dgca.bcas.constants.HttpHeaderConstants.TERMINAL_CODE;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import com.dgca.bcas.config.CentralServerHeaderProperties;
import com.dgca.bcas.enums.KeySource;
import com.dgca.bcas.logging.FlowLoggers;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.ObjectMapper;

@Component
public class SignedRestClient {
		private static Logger flowLog() {
		    return FlowLoggers.current(SignedRestClient.class);
		}

		private final RestTemplate restTemplate;
		private final ObjectWriter canonicalJsonWriter;
		private final ObjectMapper objectMapper;
	    private final DigitalSignatureService signatureService;
	    private final KeyManagementService keyManagementService;
	    private final CentralServerHeaderProperties centralServerHeaderProperties;

	    @Value("${signature.algorithm:SHA256withRSA}")
	    private String signingAlgorithm;	 

	    public SignedRestClient(
	            RestTemplate restTemplate,
	            @Qualifier("canonicalJsonWriter")
	            ObjectWriter canonicalJsonWriter,
	            ObjectMapper objectMapper,
	            DigitalSignatureService signatureService,
	            KeyManagementService keyManagementService,
	            CentralServerHeaderProperties centralServerHeaderProperties) {

	        this.restTemplate = restTemplate;
	        this.canonicalJsonWriter = canonicalJsonWriter;
	        this.objectMapper = objectMapper;
	        this.signatureService = signatureService;
	        this.keyManagementService = keyManagementService;
	        this.centralServerHeaderProperties =
	                centralServerHeaderProperties;
	    }

	    public <T> ResponseEntity<T> post(String url, Object payload, Class<T> responseType,
	            KeySource destination,String secretKeyVersion) {

	        if (destination == null || destination == KeySource.LOCAL_SERVER) {
	            throw new IllegalArgumentException(
	                    "destination must be CENTRAL or VENDOR, got: " + destination);
	        }

	        try {
	        	Object genericPayload =objectMapper.readValue(objectMapper.writeValueAsBytes(payload),
	        	                Object.class);

	        	String canonicalJson =canonicalJsonWriter.writeValueAsString(genericPayload);
	        	OwnKeyDetails ownKeyDetails = keyManagementService.getHighestSyncedPrivateKey(destination);
	        	String signature = signatureService.sign(canonicalJson, ownKeyDetails.privateKey());
	        	String keyVersion = ownKeyDetails.keyVersion();

//	            logger.info("Payload: {}", json);
//	            logger.info("Generated Signature: {}", signature);

	            HttpHeaders headers = new HttpHeaders();
	            headers.setContentType(MediaType.APPLICATION_JSON);

	            headers.add(SIGNATURE, signature);
	            headers.add(KEY_VERSION, keyVersion);
	            headers.add(SIGNING_ALGORITHM, signingAlgorithm);

	            if (StringUtils.hasText(secretKeyVersion)) {
	                headers.add(SECRET_KEY_VERSION, secretKeyVersion);
	            } else {
	                flowLog().warn("[SignedRestClient] No secretKeyVersion supplied for request to {}", url);
	            }

	            if (destination == KeySource.CENTRAL) {
	                headers.add(TERMINAL_CODE, centralServerHeaderProperties.getTerminalCode());
	                headers.add(AIRPORT_CODE, centralServerHeaderProperties.getAirportCode());
	            }
	            
	            flowLog().info("POST {} destination={} keyVersion={} secretKeyVersion={} payloadBytes={}",
	                    url, destination, keyVersion, secretKeyVersion, canonicalJson.length());

	            HttpEntity<String> entity = new HttpEntity<>(canonicalJson, headers);

	            return exchange(url, entity, responseType);

	        } catch (RestClientException ex) {
	            // Let the schedulers see 4xx/5xx/connect failures so they can tell transient from permanent.
	            throw ex;
	        } catch (Exception ex) {
	            throw new IllegalStateException("Failed to build signed request for " + url, ex);
	        }
	    }

	    // Times the call; failures propagate unchanged to the caller, which classifies them.
	    private <T> ResponseEntity<T> exchange(String url, HttpEntity<String> entity, Class<T> responseType) {
	        long start = System.nanoTime();
	        boolean completed = false;
	        try {
	            ResponseEntity<T> result = restTemplate.exchange(url, HttpMethod.POST, entity, responseType);
	            completed = true;
	            flowLog().info("POST {} -> HTTP {} in {} ms", url, result.getStatusCode().value(), (System.nanoTime() - start) / 1_000_000);
	            return result;
	        } finally {
	            if (!completed) {
	                flowLog().warn("POST {} failed after {} ms", url, (System.nanoTime() - start) / 1_000_000);
	            }
	        }
	    }

	}
