CREATE TABLE event_publish_watermark (
    singleton_id smallint PRIMARY KEY CHECK (singleton_id = 1),
    last_committed_event_sequence bigint NOT NULL CHECK (last_committed_event_sequence >= 0),
    updated_at timestamptz NOT NULL
);
INSERT INTO event_publish_watermark(singleton_id, last_committed_event_sequence, updated_at)
VALUES (1, 0, now());

CREATE TABLE raw_bulletin (
    raw_bulletin_id uuid PRIMARY KEY,
    source_entry_id text NOT NULL,
    source_updated text,
    source_url text NOT NULL,
    feed_id varchar(32) NOT NULL,
    fetched_at timestamptz NOT NULL,
    http_status integer NOT NULL,
    content_type varchar(128),
    etag text,
    last_modified text,
    compressed_original_bytes bytea NOT NULL,
    original_size integer NOT NULL CHECK (original_size >= 0),
    content_sha256 bytea NOT NULL CHECK (octet_length(content_sha256) = 32),
    product_code varchar(64),
    product_policy_version varchar(128),
    parser_version varchar(32) NOT NULL,
    disposition varchar(16) NOT NULL CHECK (disposition IN ('accepted','shadowOnly','ignored','quarantined')),
    UNIQUE(source_entry_id, content_sha256)
);

CREATE TABLE disaster_event (
    event_id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision >= 1),
    event_sequence bigint NOT NULL UNIQUE CHECK (event_sequence >= 1),
    published_at timestamptz NOT NULL,
    semantic_event_id varchar(256) NOT NULL,
    source_version_key varchar(128) NOT NULL,
    product_policy_version varchar(128) NOT NULL,
    kind varchar(32) NOT NULL CHECK (kind IN ('earthquake','tsunami','typhoon','weatherWarning')),
    notification_purpose varchar(16) NOT NULL CHECK (notification_purpose IN ('initial','update','cancellation')),
    issued_at timestamptz NOT NULL,
    observed_at timestamptz,
    status varchar(16) NOT NULL CHECK (status IN ('active','cancelled')),
    severity varchar(32) NOT NULL,
    title varchar(60) NOT NULL,
    body_summary varchar(180) NOT NULL,
    source_url text NOT NULL,
    content_hash bytea NOT NULL CHECK (octet_length(content_hash) = 32),
    PRIMARY KEY(event_id, revision),
    UNIQUE(semantic_event_id, revision),
    UNIQUE(semantic_event_id, source_version_key)
);

CREATE TABLE affected_region (
    event_id uuid NOT NULL,
    revision integer NOT NULL,
    source_area_code varchar(32) NOT NULL,
    prefecture_code char(2) NOT NULL CHECK (prefecture_code ~ '^[0-9]{2}$'),
    area_code varchar(32),
    intensity varchar(8),
    warning_level varchar(32),
    region_master_version varchar(128) NOT NULL,
    PRIMARY KEY(event_id, revision, source_area_code),
    FOREIGN KEY(event_id, revision) REFERENCES disaster_event(event_id, revision) ON DELETE CASCADE
);
CREATE INDEX affected_region_prefecture_idx ON affected_region(prefecture_code, event_id, revision);

CREATE TABLE device_installation (
    device_id uuid PRIMARY KEY,
    generation uuid NOT NULL,
    installation_revision bigint NOT NULL DEFAULT 1 CHECK (installation_revision >= 1),
    environment varchar(16) NOT NULL CHECK (environment IN ('development','production')),
    bundle_id varchar(255) NOT NULL,
    encrypted_token bytea NOT NULL,
    token_hash bytea NOT NULL CHECK (octet_length(token_hash) = 32),
    token_version bigint NOT NULL DEFAULT 1 CHECK (token_version >= 1),
    token_registered_at timestamptz NOT NULL,
    app_version varchar(64) NOT NULL,
    registration_purpose varchar(16) NOT NULL CHECK (registration_purpose IN ('normal','cleanup')),
    state varchar(32) NOT NULL CHECK (state IN ('inactive','prepared','active','disabled','cleanupPendingDelete','cleanupExpired')),
    activation_id uuid,
    prepared_product_policy_version varchar(128),
    prepared_at timestamptz,
    prepared_expires_at timestamptz,
    snapshot_boundary_sequence bigint,
    cleanup_expires_at timestamptz,
    last_expired_activation_fingerprint varchar(128),
    last_prepare_expired_at timestamptz,
    last_seen_at timestamptz NOT NULL,
    disabled_at timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);
CREATE UNIQUE INDEX device_installation_active_token_idx
    ON device_installation(environment, bundle_id, token_hash)
    WHERE state IN ('inactive','prepared','active','cleanupPendingDelete');

CREATE TABLE disaster_subscription (
    device_id uuid PRIMARY KEY REFERENCES device_installation(device_id) ON DELETE CASCADE,
    generation uuid NOT NULL,
    prefecture_codes text[] NOT NULL,
    minimum_intensity varchar(8) NOT NULL,
    enabled_kinds text[] NOT NULL,
    time_sensitive_allowed boolean NOT NULL,
    subscription_revision bigint NOT NULL CHECK (subscription_revision >= 1),
    subscription_effective_sequence bigint NOT NULL DEFAULT 0,
    sync_start_sequence bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL
);

CREATE TABLE prepared_delivery_candidate (
    activation_id uuid NOT NULL,
    device_id uuid NOT NULL REFERENCES device_installation(device_id) ON DELETE CASCADE,
    event_id uuid NOT NULL,
    revision integer NOT NULL,
    event_sequence bigint NOT NULL,
    product_policy_version varchar(128) NOT NULL,
    source_version_key varchar(128) NOT NULL,
    category varchar(32) NOT NULL,
    notification_purpose varchar(16) NOT NULL,
    event_key varchar(128) NOT NULL,
    snapshot_boundary_sequence bigint NOT NULL,
    candidate_created_at timestamptz NOT NULL,
    PRIMARY KEY(activation_id, event_id, revision, notification_purpose),
    FOREIGN KEY(event_id, revision) REFERENCES disaster_event(event_id, revision) ON DELETE CASCADE
);

CREATE TABLE delivery_job (
    job_id uuid PRIMARY KEY,
    event_id uuid,
    revision integer,
    device_id uuid NOT NULL REFERENCES device_installation(device_id) ON DELETE CASCADE,
    installation_generation uuid NOT NULL,
    token_version bigint NOT NULL,
    subscription_revision bigint NOT NULL,
    notification_purpose varchar(16) NOT NULL,
    payload jsonb NOT NULL,
    payload_hash bytea NOT NULL CHECK (octet_length(payload_hash) = 32),
    state varchar(32) NOT NULL CHECK (state IN ('queued','leased','dispatching','accepted','cancelled','expired','failed','deliveryOutcomeUnknown')),
    transport_state varchar(32),
    attempt_count integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL,
    expiration_at timestamptz NOT NULL,
    claim_token uuid,
    claimed_by varchar(128),
    leased_until timestamptz,
    dispatch_started_at timestamptz,
    apns_id uuid,
    apns_status integer,
    apns_reason varchar(128),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    UNIQUE(event_id, revision, device_id, notification_purpose)
);
CREATE INDEX delivery_job_claim_idx ON delivery_job(state, next_attempt_at, created_at);

CREATE TABLE device_mutation_idempotency (
    key_hmac bytea NOT NULL,
    key_version varchar(32) NOT NULL,
    operation varchar(64) NOT NULL,
    device_id uuid NOT NULL,
    generation uuid,
    canonical_body_hash bytea NOT NULL,
    response_status integer NOT NULL,
    response_metadata jsonb NOT NULL,
    completed_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(key_version, key_hmac)
);

CREATE TABLE disaster_challenge (
    challenge_id uuid PRIMARY KEY,
    purpose varchar(32) NOT NULL,
    environment varchar(16) NOT NULL,
    device_id uuid,
    request_id uuid NOT NULL,
    nonce_hash bytea NOT NULL CHECK (octet_length(nonce_hash) = 32),
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz,
    created_at timestamptz NOT NULL
);

CREATE TABLE feed_state (
    feed_id varchar(32) PRIMARY KEY,
    feed_url text NOT NULL,
    etag text,
    last_modified text,
    last_attempt_at timestamptz,
    last_success_at timestamptz,
    consecutive_failures integer NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL
);

INSERT INTO feed_state(feed_id, feed_url, updated_at) VALUES
('extra', 'https://www.data.jma.go.jp/developer/xml/feed/extra.xml', now()),
('eqvol', 'https://www.data.jma.go.jp/developer/xml/feed/eqvol.xml', now()),
('regular', 'https://www.data.jma.go.jp/developer/xml/feed/regular.xml', now()),
('extra_l', 'https://www.data.jma.go.jp/developer/xml/feed/extra_l.xml', now()),
('eqvol_l', 'https://www.data.jma.go.jp/developer/xml/feed/eqvol_l.xml', now()),
('regular_l', 'https://www.data.jma.go.jp/developer/xml/feed/regular_l.xml', now());
