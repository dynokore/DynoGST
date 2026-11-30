-- The immutable record of the inputs a payload was built with (INV-T-30263; INV-AC-30261, INV-REQ-591): written at build time, so that a regeneration reads no active pack and no live configuration. Insert-only: the runtime role may select and insert, never update or delete. Expand-only.
create table payload.built_payload_record (
    tenant_id uuid not null,
    doc_uuid uuid not null,
    version integer not null check (version >= 1),
    specification_family text not null check (specification_family <> ''),
    specification_release text not null check (specification_release <> ''),
    mde_pack_identifier text not null check (mde_pack_identifier <> ''),
    mde_pack_version text not null check (mde_pack_version <> ''),
    schematron_pack_version text check (schematron_pack_version <> ''),
    built_sha256 text not null check (built_sha256 ~ '^[0-9a-f]{64}$'),
    primary key (tenant_id, doc_uuid, version)
);
ALTER TABLE payload.built_payload_record ENABLE ROW LEVEL SECURITY;
ALTER TABLE payload.built_payload_record FORCE ROW LEVEL SECURITY;
create policy built_payload_record_tenant_isolation on payload.built_payload_record
    using      (tenant_id = (select payload.bound_tenant()))
    with check (tenant_id = (select payload.bound_tenant()));
grant usage on schema payload to payload_runtime;
grant select, insert on payload.built_payload_record to payload_runtime;
