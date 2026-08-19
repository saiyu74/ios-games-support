CREATE TABLE delivery_attempt (
    attempt_id uuid PRIMARY KEY,
    job_id uuid NOT NULL REFERENCES delivery_job(job_id) ON DELETE CASCADE,
    attempt_sequence integer NOT NULL CHECK (attempt_sequence > 0),
    request_apns_id uuid NOT NULL,
    provider_token_generation bigint NOT NULL CHECK (provider_token_generation >= 0),
    started_at timestamptz NOT NULL,
    finished_at timestamptz,
    outcome varchar(32) NOT NULL CHECK (outcome IN ('started','responseReceived','transportUnknown')),
    http_status integer,
    apns_reason varchar(128),
    response_apns_id uuid,
    transport_error varchar(128),
    UNIQUE(job_id, attempt_sequence),
    CHECK (
      (outcome='started' AND finished_at IS NULL AND http_status IS NULL AND transport_error IS NULL) OR
      (outcome='responseReceived' AND finished_at IS NOT NULL AND http_status IS NOT NULL AND transport_error IS NULL) OR
      (outcome='transportUnknown' AND finished_at IS NOT NULL AND http_status IS NULL AND transport_error IS NOT NULL)
    )
);

CREATE INDEX delivery_attempt_job_started_idx ON delivery_attempt(job_id, started_at);
