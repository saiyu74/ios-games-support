ALTER TABLE delivery_attempt
    ADD COLUMN response_timestamp_millis bigint CHECK (response_timestamp_millis IS NULL OR response_timestamp_millis >= 0),
    ADD COLUMN retry_after_seconds bigint CHECK (retry_after_seconds IS NULL OR retry_after_seconds >= 0);

ALTER TABLE delivery_job
    ADD COLUMN paused_response_timestamp_millis bigint
        CHECK (paused_response_timestamp_millis IS NULL OR paused_response_timestamp_millis >= 0),
    ADD COLUMN paused_retry_after_seconds bigint
        CHECK (paused_retry_after_seconds IS NULL OR paused_retry_after_seconds >= 0);

CREATE INDEX delivery_job_clock_paused_idx
    ON delivery_job(updated_at, job_id)
    WHERE transport_state='responseReceivedClockPaused';
