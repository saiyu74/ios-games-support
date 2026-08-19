ALTER TABLE raw_bulletin ADD COLUMN quarantine_reviewed_at timestamptz;

CREATE INDEX raw_bulletin_audit_idx
    ON raw_bulletin(source_entry_id, last_audited_at DESC);
CREATE INDEX raw_bulletin_retention_idx
    ON raw_bulletin(disposition, fetched_at);

CREATE TABLE delivery_category_halt (
    category varchar(32) PRIMARY KEY CHECK (category IN ('earthquake','tsunami','typhoon','weatherWarning')),
    reason varchar(64) NOT NULL,
    source_entry_hash bytea NOT NULL CHECK (octet_length(source_entry_hash) = 32),
    halted_at timestamptz NOT NULL,
    cleared_at timestamptz
);
