-- V1__init_schema.sql
-- Initial schema for FRDAC Local Server

CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

CREATE TABLE IF NOT EXISTS master_airport (
    airport_id      UUID PRIMARY KEY,
    airport_code    VARCHAR(10)  UNIQUE NOT NULL,
    airport_name    VARCHAR(150) NOT NULL,
    city            VARCHAR(100),
    state           VARCHAR(100),
    status          INTEGER      DEFAULT 1,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS master_terminal (
    terminal_id     UUID PRIMARY KEY,
    airport_id      UUID REFERENCES master_airport(airport_id),
    terminal_code   VARCHAR(20),
    terminal_name   VARCHAR(100),
    status          INTEGER      DEFAULT 1,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS master_zone (
    zone_id         UUID PRIMARY KEY,
    terminal_id     UUID REFERENCES master_terminal(terminal_id),
    zone_code       VARCHAR(10),
    zone_name       VARCHAR(150),
    status          INTEGER      DEFAULT 1,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS master_gate (
    gate_id         UUID PRIMARY KEY,
    zone_id         UUID REFERENCES master_zone(zone_id),
    gate_code       VARCHAR(20),
    gate_type       VARCHAR(30),
    status          INTEGER      DEFAULT 1,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS device_master (
    device_id           UUID PRIMARY KEY,
    device_serial_no    VARCHAR(100) UNIQUE NOT NULL,
    vendor_name         VARCHAR(100),
    model               VARCHAR(100),
    gate_id             UUID REFERENCES master_gate(gate_id),
    sdk_version         VARCHAR(50),
    firmware_version    VARCHAR(50),
    status              INTEGER,
    last_heartbeat      TIMESTAMP,
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          VARCHAR(100) NOT NULL,
    updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by          VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS device_health_event (
    event_id        UUID PRIMARY KEY,
    device_id       UUID REFERENCES device_master(device_id),
    event_type      VARCHAR(50),
    severity        INTEGER,
    details         TEXT,
    event_time      TIMESTAMP,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS permit_holder (
    holder_id           UUID PRIMARY KEY,
    user_id             VARCHAR(100) NOT NULL,
    aep_number          VARCHAR(50),
    holder_name         VARCHAR(150),
    entity_name         VARCHAR(150),
    employment_type     INTEGER,
    nationality         VARCHAR(50),
    status              INTEGER,
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          VARCHAR(100) NOT NULL,
    updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by          VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS permit_master (
    permit_id       UUID PRIMARY KEY,
    holder_id       UUID REFERENCES permit_holder(holder_id),
    permit_type     INTEGER,
    valid_from      DATE,
    valid_to        DATE,
    status          INTEGER,
    last_updated    TIMESTAMP,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS permit_zone_mapping (
    permit_id       UUID REFERENCES permit_master(permit_id),
    zone_id         UUID REFERENCES master_zone(zone_id),
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL,
    PRIMARY KEY (permit_id, zone_id)
);

CREATE TABLE IF NOT EXISTS face_template (
    template_id         UUID PRIMARY KEY,
    holder_id           UUID REFERENCES permit_holder(holder_id),
    template_hash       VARCHAR(256),
    encrypted_template  BYTEA,
    algorithm_version   VARCHAR(50),
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          VARCHAR(100) NOT NULL,
    updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by          VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS access_log (
    access_id       UUID PRIMARY KEY,
    device_id       UUID REFERENCES device_master(device_id),
    permit_id       UUID REFERENCES permit_master(permit_id),
    zone_id         UUID REFERENCES master_zone(zone_id),
    auth_mode       INTEGER,
    decision        INTEGER,
    deny_reason     VARCHAR(100),
    match_score     NUMERIC(5,2),
    event_time      TIMESTAMP,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS security_alert (
    alert_id        UUID PRIMARY KEY,
    device_id       UUID,
    permit_id       UUID,
    alert_type      VARCHAR(50),
    severity        INTEGER,
    description     TEXT,
    raised_time     TIMESTAMP,
    synced          BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS sync_payload_store (
    payload_id      UUID PRIMARY KEY,
    storage_type    INTEGER      NOT NULL DEFAULT 1,
    payload_data    JSONB,
    payload_ref     TEXT,
    stored_at       TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS sync_outbox_central (
    sync_id         UUID PRIMARY KEY,
    entity_type     VARCHAR(50),
    entity_id       UUID,
    payload_id      UUID REFERENCES sync_payload_store(payload_id),
    sync_type       INTEGER      NOT NULL DEFAULT 1,
    is_synced       BOOLEAN      NOT NULL DEFAULT FALSE,
    retry_count     INT          DEFAULT 0,
    status          INTEGER,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS sync_inbox_central (
    sync_id         UUID PRIMARY KEY,
    source          VARCHAR(50),
    payload_id      UUID REFERENCES sync_payload_store(payload_id),
    sync_type       INTEGER      NOT NULL DEFAULT 1,
    is_synced       BOOLEAN      NOT NULL DEFAULT FALSE,
    processed       BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS sync_outbox_device (
    sync_id         UUID PRIMARY KEY,
    device_id       UUID REFERENCES device_master(device_id),
    entity_type     VARCHAR(50),
    entity_id       UUID,
    payload_id      UUID REFERENCES sync_payload_store(payload_id),
    sync_type       INTEGER      NOT NULL DEFAULT 1,
    is_synced       BOOLEAN      NOT NULL DEFAULT FALSE,
    status          INTEGER,
    retry_count     INT          DEFAULT 0,
    pushed_at       TIMESTAMP,
    confirmed_at    TIMESTAMP,
    failure_reason  TEXT,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS sync_inbox_device (
    sync_id             UUID PRIMARY KEY,
    device_id           UUID REFERENCES device_master(device_id),
    entity_type         VARCHAR(50),
    device_entity_id    VARCHAR(100),
    payload_id          UUID REFERENCES sync_payload_store(payload_id),
    sync_type           INTEGER      NOT NULL DEFAULT 1,
    bulk_batch_id       UUID,
    bulk_sequence       INT,
    is_synced           BOOLEAN      NOT NULL DEFAULT FALSE,
    processed           BOOLEAN      NOT NULL DEFAULT FALSE,
    processing_status   INTEGER,
    failure_reason      TEXT,
    received_at         TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    processed_at        TIMESTAMP,
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          VARCHAR(100) NOT NULL,
    updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by          VARCHAR(100) NOT NULL
);

CREATE TABLE IF NOT EXISTS audit_event (
    audit_id        UUID PRIMARY KEY,
    actor           VARCHAR(100),
    action          VARCHAR(100),
    entity          VARCHAR(50),
    entity_id       UUID,
    timestamp       TIMESTAMP,
    remarks         TEXT,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      VARCHAR(100) NOT NULL,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      VARCHAR(100) NOT NULL
);
