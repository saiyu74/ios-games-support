CREATE TABLE delivery_category_halt_audit (
    audit_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    category varchar(32) NOT NULL CHECK (category IN ('earthquake','tsunami','typhoon','weatherWarning')),
    action varchar(32) NOT NULL CHECK (action IN ('reviewed_clear')),
    operator_hash bytea NOT NULL CHECK (octet_length(operator_hash) = 32),
    approver_hash bytea NOT NULL CHECK (octet_length(approver_hash) = 32),
    occurred_at timestamptz NOT NULL
);

CREATE INDEX delivery_category_halt_audit_category_time_idx
    ON delivery_category_halt_audit(category, occurred_at DESC);
