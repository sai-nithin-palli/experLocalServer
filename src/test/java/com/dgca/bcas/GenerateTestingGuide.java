package com.dgca.bcas;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

public class GenerateTestingGuide {

    public static void main(String[] args) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair centralKeyPair = kpg.generateKeyPair();
        KeyPair vendorKeyPair = kpg.generateKeyPair();
        KeyPair localKeyPair = kpg.generateKeyPair();

        ObjectMapper mapper = new ObjectMapper();
        mapper.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

        StringBuilder sb = new StringBuilder();
        sb.append("=== BCAS API TESTING GUIDE ===\n\n");
        sb.append("This document contains EXHAUSTIVE payload data mirroring the V6.0 Document exactly.\n\n");

        sb.append("=== STEP 1: INITIAL KEY SETUP (/addKey) ===\n\n");
        appendKey(sb, "LOCAL_SERVER", "PRIVATE", localKeyPair.getPrivate().getEncoded());
        appendKey(sb, "LOCAL_SERVER", "PUBLIC", localKeyPair.getPublic().getEncoded());
        appendKey(sb, "CENTRAL", "PUBLIC", centralKeyPair.getPublic().getEncoded());
        appendKey(sb, "VENDOR", "PUBLIC", vendorKeyPair.getPublic().getEncoded(), "VEND01");

        sb.append("=== STEP 2: TEST INBOUND SYNC APIs ===\n");
        
        // 1. setBulkAEPData
        ObjectNode aepReq = mapper.createObjectNode();
        aepReq.put("requestId", "req001");
        aepReq.put("recordCount", 1);
        ArrayNode aepList = mapper.createArrayNode();
        ObjectNode aep = mapper.createObjectNode();
        aep.put("aepNumber", "5345346");
        aep.put("aepName", "AEP Name");
        aep.put("aepDesignation", "RD");
        aep.put("aepGender", "M");
        aep.put("aepType", "PERMANANT");
        aep.put("transactionType", "ADD");
        aep.put("userId", "111111");
        aep.put("status", "ACTIVE");
        aep.put("validaityFrom", "2026-06-25T10:00:00");
        aep.put("validaityTo", "2027-06-25T10:00:00");
        aep.put("airportId", "HYD");
        ArrayNode deviceIds = mapper.createArrayNode();
        deviceIds.add("DEV-01");
        aep.set("deviceIds", deviceIds);
        aepList.add(aep);
        aepReq.set("aepList", aepList);
        appendApi(sb, "POST /setBulkAEPData (CENTRAL)", mapper, aepReq, centralKeyPair.getPrivate(), null);

        // 2. setDeviceDetails
        ObjectNode devReq = mapper.createObjectNode();
        devReq.put("requestId", "req002");
        ArrayNode devList = mapper.createArrayNode();
        ObjectNode dev = mapper.createObjectNode();
        dev.put("deviceId", "DEV-ACS-001");
        dev.put("deviceCode", "638321eca21bf0a");
        dev.put("deviceName", "Main Entry ACS Panel");
        dev.put("deviceType", "ACCESS_CONTROLLER");
        dev.put("deviceCategory", "ACCESS_CONTROL");
        dev.put("airport", "HYD");
        dev.put("terminal", "T1");
        dev.put("zone", "A");
        dev.put("deviceStatus", "ACTIVE");
        dev.put("updatedDateTime", "2026-05-11T11:15:00");
        dev.put("punchMode", "IN");
        devList.add(dev);
        devReq.set("devices", devList);
        appendApi(sb, "POST /setDeviceDetails (CENTRAL)", mapper, devReq, centralKeyPair.getPrivate(), null);

        // 3. syncDeviceAccessLogs
        ObjectNode logReq = mapper.createObjectNode();
        logReq.put("requestId", "req003");
        ArrayNode logsList = mapper.createArrayNode();
        ObjectNode logEntry = mapper.createObjectNode();
        logEntry.put("txnId", "101");
        logEntry.put("deviceCode", "638321eca21bf0a");
        logEntry.put("deviceSerialNo", "443");
        logEntry.put("eventTime", "2025-05-01T10:30:00");
        logEntry.put("eventType", "IN");
        logEntry.put("terminal", "T1");
        logEntry.put("zone", "A");
        logEntry.put("doorId", "d1");
        logEntry.put("aep", "686423");
        logEntry.put("decision", "GRANTED");
        logEntry.put("punchType", "QR");
        logsList.add(logEntry);
        logReq.set("logs", logsList);
        appendApi(sb, "POST /syncDeviceAccessLogs (VENDOR)", mapper, logReq, vendorKeyPair.getPrivate(), "VEND01");

        // 4. syncDeviceAlerts
        ObjectNode alertReq = mapper.createObjectNode();
        alertReq.put("requestId", "req004");
        ArrayNode alertList = mapper.createArrayNode();
        ObjectNode alert = mapper.createObjectNode();
        alert.put("airport", "HYD");
        alert.put("deviceCode", "638321eca21bf0a");
        alert.put("terminal", "T1");
        alert.put("zone", "A");
        alert.put("deviceSerialNo", "443");
        alert.put("eventTime", "2025-05-01T10:30:00");
        alert.put("alertType", "AL001");
        alert.put("alertDescription", "tamper");
        alertList.add(alert);
        alertReq.set("alerts", alertList);
        appendApi(sb, "POST /syncDeviceAlerts (VENDOR)", mapper, alertReq, vendorKeyPair.getPrivate(), "VEND01");

        // 5. syncDeviceHeartBeat
        ObjectNode hbReq = mapper.createObjectNode();
        hbReq.put("requestId", "req005");
        hbReq.put("status", "ONLINE");
        appendApi(sb, "POST /syncDeviceHeartBeat (VENDOR)", mapper, hbReq, vendorKeyPair.getPrivate(), "VEND01");
        
        // 6. updateAEPDeviceSyncStatus
        ObjectNode upReq = mapper.createObjectNode();
        upReq.put("requestId", "req006");
        upReq.put("deviceCode", "638321eca21bf0a");
        ArrayNode uAepList = mapper.createArrayNode();
        uAepList.add("5345346");
        upReq.set("aepList", uAepList);
        appendApi(sb, "POST /updateAEPDeviceSyncStatus (VENDOR)", mapper, upReq, vendorKeyPair.getPrivate(), "VEND01");
        
        // 7. setDeviceKeySyncStatus
        ObjectNode kssReq = mapper.createObjectNode();
        kssReq.put("requestId", "req007");
        kssReq.put("deviceCode", "638321eca21bf0a");
        kssReq.put("status", "SYNCED");
        appendApi(sb, "POST /setDeviceKeySyncStatus (VENDOR)", mapper, kssReq, vendorKeyPair.getPrivate(), "VEND01");
        
        // 8. setEncryptionKey
        ObjectNode encReq = mapper.createObjectNode();
        encReq.put("requestId", "req008");
        encReq.put("keyDetails", "AES_ENCRYPTED_BASE64_STRING_HERE");
        appendApi(sb, "POST /setEncryptionKey (CENTRAL)", mapper, encReq, centralKeyPair.getPrivate(), null);

        Files.write(new File("api_testing_guide.txt").toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("Generated api_testing_guide.txt");
    }

    private static void appendKey(StringBuilder sb, String source, String type, byte[] keyBytes) {
        appendKey(sb, source, type, keyBytes, null);
    }

    private static void appendKey(StringBuilder sb, String source, String type, byte[] keyBytes, String vendorCode) {
        sb.append("-- ").append(source).append(" ").append(type).append(" --\n");
        sb.append("{\n");
        sb.append("  \"source\": \"").append(source).append("\",\n");
        if (vendorCode != null) {
            sb.append("  \"vendorCode\": \"").append(vendorCode).append("\",\n");
        }
        sb.append("  \"keyVersion\": \"V1\",\n");
        sb.append("  \"algorithm\": \"RSA\",\n");
        sb.append("  \"keyType\": \"").append(type).append("\",\n");
        sb.append("  \"keyValue\": \"").append(Base64.getEncoder().encodeToString(keyBytes)).append("\"\n");
        sb.append("}\n\n");
    }

    private static void appendApi(StringBuilder sb, String title, ObjectMapper mapper, ObjectNode req, PrivateKey pk, String vendorCode) throws Exception {
        Map<String, Object> map = mapper.convertValue(req, TreeMap.class);
        String canonicalJson = mapper.writeValueAsString(map);
        
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(pk);
        sig.update(canonicalJson.getBytes(StandardCharsets.UTF_8));
        String signature = Base64.getEncoder().encodeToString(sig.sign());

        sb.append("-- API: ").append(title).append(" --\n");
        sb.append("Headers:\n");
        sb.append("X-Key-Version: V1\n");
        if (vendorCode != null) sb.append("X-Vendor-Code: ").append(vendorCode).append("\n");
        sb.append("X-Signature: ").append(signature).append("\n\n");
        sb.append("Body:\n");
        sb.append(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(req)).append("\n\n");
    }
}
// Let's rewrite the script to include all APIs.
