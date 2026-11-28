SET lock_timeout = '5s';

-- INV-T-28563, INV-REQ-506 / API-17: the stored dry run of a rate file (upload, then validate and preview, then
-- apply), modelled on masterdata.rate_import (V202611091200). Its rows are the ones an apply may write.
CREATE TABLE masterdata.rate_import_dry_run (
    id            uuid        PRIMARY KEY,
    tenant_id     uuid        NOT NULL,
    dry_run_id    text        NOT NULL CHECK (length(dry_run_id) BETWEEN 1 AND 40),
    entity_ref    text        NOT NULL CHECK (length(entity_ref) BETWEEN 1 AND 40),
    actor_ref     text        NOT NULL CHECK (length(actor_ref) BETWEEN 1 AND 128), -- never from the request
    source        text        NOT NULL CHECK (length(source) >= 1),
    file_hash     text        NOT NULL CHECK (length(file_hash) <= 128), -- optional in the contract: '' when absent
    row_count     integer     NOT NULL CHECK (row_count >= 0),
    rows          jsonb       NOT NULL,
    state         text        NOT NULL CHECK (state IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
    started_at    timestamptz NOT NULL,
    completed_at  timestamptz,
    result        jsonb,
    error         jsonb,
    created_at    timestamptz NOT NULL,
    updated_at    timestamptz NOT NULL,
    version       bigint      NOT NULL CHECK (version >= 0),
    UNIQUE (tenant_id, dry_run_id),
    CHECK ((state = 'SUCCEEDED') = (result IS NOT NULL)
        AND (state = 'FAILED') = (error IS NOT NULL)
        AND (state = 'RUNNING') = (completed_at IS NULL))
);

ALTER TABLE masterdata.rate_import_dry_run ENABLE ROW LEVEL SECURITY;
ALTER TABLE masterdata.rate_import_dry_run FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON masterdata.rate_import_dry_run
    USING      (tenant_id = (select masterdata.bound_tenant()))
    WITH CHECK (tenant_id = (select masterdata.bound_tenant()));

GRANT SELECT, INSERT, UPDATE ON masterdata.rate_import_dry_run TO masterdata_runtime;

-- The reviewed dry run an import applied. Null only on the records written before this migration (expand only).
ALTER TABLE masterdata.rate_import
    ADD COLUMN dry_run_id text CHECK (length(dry_run_id) BETWEEN 1 AND 40);
