ALTER TABLE raw_bulletin ADD COLUMN last_audited_at timestamptz;
UPDATE raw_bulletin SET last_audited_at = fetched_at WHERE last_audited_at IS NULL;
ALTER TABLE raw_bulletin ALTER COLUMN last_audited_at SET NOT NULL;
