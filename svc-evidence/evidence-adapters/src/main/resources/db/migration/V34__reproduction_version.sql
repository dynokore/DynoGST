-- V34__reproduction_version.sql (INV-T-29347; INV-REQ-1345, INV-AC-29346).
--
-- The versions that the reproduction of a submission states, each written from the event that made the decision: one
-- row per document version, kind and payload digest. MAPPING and SCOPE carry an empty digest; SCHEMATRON carries the
-- digest of the payload it validated, because one document version can be reported with other payload bytes. The
-- table is append-only the same way as evidence.acknowledgement_locator in V16 (CS-22), and TRUNCATE is refused too.
-- It alters no existing object.

create table evidence.reproduction_version (
    tenant_id uuid not null,
    doc_uuid uuid not null,
    version integer not null check (version >= 1),
    kind text not null check (kind in ('MAPPING', 'SCOPE', 'SCHEMATRON')),
    pack_version text not null check (char_length(pack_version) between 1 and 64),
    payload_sha256 text not null,
    source_event_id text not null,
    recorded_at timestamptz not null,
    unique (tenant_id, doc_uuid, version, kind, payload_sha256),
    constraint reproduction_version_digest_by_kind check ((kind = 'SCHEMATRON') = (payload_sha256 <> ''))
);
ALTER TABLE evidence.reproduction_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE evidence.reproduction_version FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON evidence.reproduction_version
    USING      (tenant_id = (select evidence.bound_tenant()))
    WITH CHECK (tenant_id = (select evidence.bound_tenant()));
REVOKE UPDATE, DELETE, TRUNCATE ON evidence.reproduction_version FROM evidence_runtime;
CREATE OR REPLACE FUNCTION evidence.reproduction_version_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'CS-22: % is append-only; % is refused', TG_TABLE_NAME, TG_OP;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER reproduction_version_no_mutation
    BEFORE UPDATE OR DELETE ON evidence.reproduction_version
    FOR EACH ROW EXECUTE FUNCTION evidence.reproduction_version_immutable();
CREATE TRIGGER reproduction_version_no_truncate
    BEFORE TRUNCATE ON evidence.reproduction_version
    FOR EACH STATEMENT EXECUTE FUNCTION evidence.reproduction_version_immutable();
grant select, insert on evidence.reproduction_version to evidence_runtime;
