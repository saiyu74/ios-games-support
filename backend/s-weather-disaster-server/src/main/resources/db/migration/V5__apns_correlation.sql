ALTER TABLE delivery_job ADD COLUMN collapse_id varchar(64);

UPDATE delivery_job
SET collapse_id = event_id::text || '.' || notification_purpose
WHERE collapse_id IS NULL;

ALTER TABLE delivery_job ALTER COLUMN collapse_id SET NOT NULL;
ALTER TABLE delivery_job ADD CONSTRAINT delivery_job_collapse_id_valid
    CHECK (octet_length(collapse_id) BETWEEN 1 AND 64 AND collapse_id ~ '^[\x20-\x7E]+$');
