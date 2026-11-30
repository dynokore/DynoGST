SET lock_timeout = '5s';

-- INV-T-26302, INV-REQ-952: the pack activations of a tenant that proceeded without review, as the
-- UnreviewedActivationRecorded event of rules-svc carries them (event-carried state transfer). The readiness run lists
-- them as a fact. The runtime role may insert and select; it can never change or delete a row.
create table submission.unreviewed_activation (
    tenant_id uuid not null,
    pack_type text not null,
    pack_version text not null,
    effective_from date not null,
    recorded_at timestamptz not null,
    primary key (tenant_id, pack_type, pack_version)
);
comment on column submission.unreviewed_activation.tenant_id is 'class: operational';
comment on column submission.unreviewed_activation.pack_type is 'class: operational';
comment on column submission.unreviewed_activation.pack_version is 'class: operational';
comment on column submission.unreviewed_activation.effective_from is 'class: operational';
comment on column submission.unreviewed_activation.recorded_at is 'class: operational';

alter table submission.unreviewed_activation enable row level security;
alter table submission.unreviewed_activation force row level security;
create policy unreviewed_activation_tenant_isolation on submission.unreviewed_activation
    using      (tenant_id = (select submission.bound_tenant()))
    with check (tenant_id = (select submission.bound_tenant()));
grant select, insert on submission.unreviewed_activation to submission_runtime;
