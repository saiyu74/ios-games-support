ALTER TABLE delivery_category_halt_audit ADD COLUMN operator_approval_hash bytea;
ALTER TABLE delivery_category_halt_audit ADD COLUMN approver_approval_hash bytea;

ALTER TABLE delivery_category_halt_audit ADD CONSTRAINT category_halt_operator_approval_hash_length
    CHECK (operator_approval_hash IS NULL OR octet_length(operator_approval_hash) = 32);
ALTER TABLE delivery_category_halt_audit ADD CONSTRAINT category_halt_approver_approval_hash_length
    CHECK (approver_approval_hash IS NULL OR octet_length(approver_approval_hash) = 32);

CREATE UNIQUE INDEX category_halt_operator_approval_once
    ON delivery_category_halt_audit(operator_approval_hash) WHERE operator_approval_hash IS NOT NULL;
CREATE UNIQUE INDEX category_halt_approver_approval_once
    ON delivery_category_halt_audit(approver_approval_hash) WHERE approver_approval_hash IS NOT NULL;
