-- Replica of the entity lists per Access Point connection (INV-T-31579; INV-AC-31573), applied from AccessPointRouteChanged.
create table payload.ap_connection_version (
    tenant_id uuid not null,
    connection_ref text not null check (char_length(connection_ref) between 1 and 40),
    version integer not null check (version >= 1),
    primary key (tenant_id, connection_ref)
);
create table payload.ap_connection_entity (
    tenant_id uuid not null,
    connection_ref text not null check (char_length(connection_ref) between 1 and 40),
    entity_ref text not null check (char_length(entity_ref) between 1 and 40),
    primary key (tenant_id, connection_ref, entity_ref)
);
create index ap_connection_entity_entity_idx on payload.ap_connection_entity (tenant_id, entity_ref);
ALTER TABLE payload.ap_connection_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE payload.ap_connection_version FORCE ROW LEVEL SECURITY;
create policy ap_connection_version_tenant_isolation on payload.ap_connection_version
    using      (tenant_id = (select payload.bound_tenant()))
    with check (tenant_id = (select payload.bound_tenant()));
ALTER TABLE payload.ap_connection_entity ENABLE ROW LEVEL SECURITY;
ALTER TABLE payload.ap_connection_entity FORCE ROW LEVEL SECURITY;
create policy ap_connection_entity_tenant_isolation on payload.ap_connection_entity
    using      (tenant_id = (select payload.bound_tenant()))
    with check (tenant_id = (select payload.bound_tenant()));
grant usage on schema payload to payload_runtime;
grant select, insert, update on payload.ap_connection_version to payload_runtime;
grant select, insert, delete on payload.ap_connection_entity to payload_runtime;
