-- V202612021000__create_entity_period.sql (INV-T-27456, INV-REQ-1206, INV-AC-27451).
--
-- The period records of an entity, kept from the event PeriodRecordsChanged of tenancy-svc (event-carried state
-- transfer; no read of another service's schema). The last day of a period is needed for the pack version and the
-- periodRef is opaque, so the service answers it from these rows. The set of an entity is replaced as a whole when a
-- strictly higher version arrives. Relational columns only: no document, no personal data.
create table reconciliation.entity_period_set (
    tenant_id uuid not null,
    entity_ref text not null check (btrim(entity_ref) <> ''),
    version bigint not null check (version >= 1),
    received_at timestamptz not null,
    primary key (tenant_id, entity_ref)
);
create table reconciliation.entity_period (
    tenant_id uuid not null,
    entity_ref text not null,
    period_ref text not null check (btrim(period_ref) <> ''),
    period_start date not null,
    period_end date not null,
    check (period_end >= period_start),
    primary key (tenant_id, entity_ref, period_ref),
    foreign key (tenant_id, entity_ref) references reconciliation.entity_period_set (tenant_id, entity_ref)
        on delete cascade
);

comment on column reconciliation.entity_period_set.entity_ref is 'class: operational';
comment on column reconciliation.entity_period_set.version is 'class: operational';
comment on column reconciliation.entity_period_set.received_at is 'class: operational';
comment on column reconciliation.entity_period.entity_ref is 'class: operational';
comment on column reconciliation.entity_period.period_ref is 'class: operational';
comment on column reconciliation.entity_period.period_start is 'class: operational';
comment on column reconciliation.entity_period.period_end is 'class: operational';

ALTER TABLE reconciliation.entity_period_set ENABLE ROW LEVEL SECURITY;
ALTER TABLE reconciliation.entity_period_set FORCE ROW LEVEL SECURITY;
CREATE POLICY entity_period_set_tenant_isolation ON reconciliation.entity_period_set
    USING      (tenant_id = (select reconciliation.bound_tenant()))
    WITH CHECK (tenant_id = (select reconciliation.bound_tenant()));
ALTER TABLE reconciliation.entity_period ENABLE ROW LEVEL SECURITY;
ALTER TABLE reconciliation.entity_period FORCE ROW LEVEL SECURITY;
CREATE POLICY entity_period_tenant_isolation ON reconciliation.entity_period
    USING      (tenant_id = (select reconciliation.bound_tenant()))
    WITH CHECK (tenant_id = (select reconciliation.bound_tenant()));

revoke truncate on reconciliation.entity_period_set from reconciliation_runtime;
revoke truncate on reconciliation.entity_period from reconciliation_runtime;
grant select, insert, update on reconciliation.entity_period_set to reconciliation_runtime;
grant select, insert, delete on reconciliation.entity_period to reconciliation_runtime;
