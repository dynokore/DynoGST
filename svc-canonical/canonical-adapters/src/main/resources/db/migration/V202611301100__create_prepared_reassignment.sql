-- V202611301100__create_prepared_reassignment.sql (INV-T-31082; INV-REQ-706, ruling INV-Q-31031).
-- The recomputation of the period of unacknowledged documents, held as prepared once per FilingFrequencyChanged event.
-- Event-carried state transfer into a service-owned table. Least privilege (NIST SP 800-53 AC-6): SELECT, INSERT, and
-- UPDATE of the confirmation columns only; no DELETE.
CREATE TABLE canonical.prepared_reassignment (
    tenant_id uuid NOT NULL,
    reassignment_id uuid NOT NULL,
    entity_ref text NOT NULL CHECK (length(btrim(entity_ref)) >= 1),
    span_start date NOT NULL,
    span_end date NOT NULL,
    period_records_version bigint NOT NULL CHECK (period_records_version >= 1),
    reason_codes text[] NOT NULL CHECK (reason_codes = ARRAY['PER-004']::text[]
        OR reason_codes = ARRAY['PER-004', 'PER-005']::text[]),
    affected_count integer NOT NULL CHECK (affected_count >= 0),
    reassignment_status text NOT NULL CHECK (reassignment_status IN ('PREPARED', 'CONFIRMED')),
    prepared_at timestamptz NOT NULL,
    confirmed_at timestamptz,
    confirmed_by text,
    PRIMARY KEY (tenant_id, reassignment_id),
    CONSTRAINT prepared_reassignment_span CHECK (span_end >= span_start),
    CONSTRAINT prepared_reassignment_confirmation CHECK (
        (reassignment_status = 'PREPARED' AND confirmed_at IS NULL AND confirmed_by IS NULL)
        OR (reassignment_status = 'CONFIRMED' AND confirmed_at IS NOT NULL AND confirmed_by IS NOT NULL))
);
ALTER TABLE canonical.prepared_reassignment ENABLE ROW LEVEL SECURITY;
ALTER TABLE canonical.prepared_reassignment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON canonical.prepared_reassignment
    USING      (tenant_id = (select canonical.bound_tenant()))
    WITH CHECK (tenant_id = (select canonical.bound_tenant()));
GRANT SELECT, INSERT ON canonical.prepared_reassignment TO canonical_runtime;
GRANT UPDATE (reassignment_status, confirmed_at, confirmed_by) ON canonical.prepared_reassignment TO canonical_runtime;
