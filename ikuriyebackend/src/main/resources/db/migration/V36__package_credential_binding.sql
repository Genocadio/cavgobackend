-- V36: NexID physical credential stock, first-acceptance binding, clone detection,
-- and consume/retry outbox.
--
-- Plaintext NexID credentials and quick codes are never stored here. We keep
-- SHA-256 hashes for lookup and AES-GCM-encrypted values for the provisioning
-- service that must present the credential to NexID during binding.

CREATE TABLE IF NOT EXISTS package_credential_stock (
    id                       UUID PRIMARY KEY,
    public_code              VARCHAR(6) NOT NULL,
    public_code_hash         VARCHAR(64) NOT NULL,
    credential_hash          VARCHAR(64) NOT NULL,
    nexid_credential_id_hash VARCHAR(64) NULL,
    nexid_ref                VARCHAR(64) NULL,
    encrypted_token          TEXT NULL,
    encrypted_quick_code     TEXT NULL,
    quick_code_hash          VARCHAR(64) NULL,
    status                   VARCHAR(24) NOT NULL,
    package_id               UUID NULL REFERENCES packages(id) ON DELETE RESTRICT,
    bound_by                 BIGINT NULL,
    bound_at                 TIMESTAMPTZ NULL,
    consumed_at              TIMESTAMPTZ NULL,
    void_reason              TEXT NULL,
    batch_id                 VARCHAR(128) NULL,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Single-use invariants. These are the hard stop against a sticker being
-- attached to a second package, even if application checks are bypassed.
CREATE UNIQUE INDEX IF NOT EXISTS uq_pkg_credential_public_code_hash
    ON package_credential_stock(public_code_hash);
CREATE UNIQUE INDEX IF NOT EXISTS uq_pkg_credential_public_code
    ON package_credential_stock(public_code);
CREATE UNIQUE INDEX IF NOT EXISTS uq_pkg_credential_credential_hash
    ON package_credential_stock(credential_hash);
CREATE UNIQUE INDEX IF NOT EXISTS uq_pkg_credential_nexid_id_hash
    ON package_credential_stock(nexid_credential_id_hash) WHERE nexid_credential_id_hash IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uq_pkg_credential_ref
    ON package_credential_stock(nexid_ref) WHERE nexid_ref IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uq_pkg_credential_package
    ON package_credential_stock(package_id) WHERE package_id IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uq_pkg_credential_quick_code_hash
    ON package_credential_stock(quick_code_hash) WHERE quick_code_hash IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_pkg_credential_status ON package_credential_stock(status);
CREATE INDEX IF NOT EXISTS idx_pkg_credential_bound_by ON package_credential_stock(bound_by);

CREATE TABLE IF NOT EXISTS package_credential_scan_event (
    id           UUID PRIMARY KEY,
    stock_id     UUID NOT NULL REFERENCES package_credential_stock(id) ON DELETE CASCADE,
    actor_id     BIGINT NOT NULL,
    source       VARCHAR(16) NOT NULL,
    device_hash  VARCHAR(64) NULL,
    ip_hash      VARCHAR(64) NULL,
    latitude     DOUBLE PRECISION NULL,
    longitude    DOUBLE PRECISION NULL,
    clone_flag   BOOLEAN NOT NULL DEFAULT FALSE,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_credential_scan_stock_time
    ON package_credential_scan_event(stock_id, created_at);
CREATE INDEX IF NOT EXISTS idx_credential_scan_actor_time
    ON package_credential_scan_event(actor_id, created_at);
CREATE INDEX IF NOT EXISTS idx_credential_scan_device_time
    ON package_credential_scan_event(device_hash, created_at) WHERE device_hash IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_credential_scan_ip_time
    ON package_credential_scan_event(ip_hash, created_at) WHERE ip_hash IS NOT NULL;

CREATE TABLE IF NOT EXISTS package_credential_outbox (
    id                UUID PRIMARY KEY,
    stock_id          UUID NOT NULL REFERENCES package_credential_stock(id) ON DELETE CASCADE,
    operation         VARCHAR(24) NOT NULL,
    status            VARCHAR(24) NOT NULL,
    idempotency_key   VARCHAR(160) NOT NULL,
    attempts          INTEGER NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error_code   VARCHAR(64) NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_credential_outbox_idem
    ON package_credential_outbox(idempotency_key);
CREATE INDEX IF NOT EXISTS idx_credential_outbox_due
    ON package_credential_outbox(status, next_attempt_at);
