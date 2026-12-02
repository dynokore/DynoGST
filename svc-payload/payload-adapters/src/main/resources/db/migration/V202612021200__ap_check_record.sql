-- The record of the Access Point's documented wrongful GST charge check per connection (INV-T-31536; INV-REQ-1311
-- behavior 4, INV-AC-31532). recorded_by holds a user ID, never a role (INV-Q-10647). The row is written once and
-- never changed: the runtime role holds select and insert only.
create table payload.ap_check_record (
    tenant_id uuid not null,
    entity_ref text not null,
    connection_ref text not null,
    recorded_by text not null check (char_length(btrim(recorded_by)) > 0),
    recorded_at timestamptz not null,
    primary key (tenant_id, entity_ref, connection_ref)
);
ALTER TABLE payload.ap_check_record ENABLE ROW LEVEL SECURITY;
ALTER TABLE payload.ap_check_record FORCE ROW LEVEL SECURITY;
create policy ap_check_record_tenant_isolation on payload.ap_check_record
    using      (tenant_id = (select payload.bound_tenant()))
    with check (tenant_id = (select payload.bound_tenant()));
grant usage on schema payload to payload_runtime;
grant select, insert on payload.ap_check_record to payload_runtime;
