SET lock_timeout = '5s';

-- INV-T-30718, INV-REQ-577: the SUB-015 amendment hold of one document version, insert-only. The runtime role may
-- select and insert; it can never update or delete. No resolution table: the release slice declares it.
create table submission.amendment_hold (
    tenant_id uuid not null,
    doc_uuid text not null,
    version integer not null check (version >= 1),
    hold_id uuid not null,
    entity_ref text not null,
    code text not null check (code = 'SUB-015'),
    raised_at timestamptz not null,
    primary key (tenant_id, doc_uuid, version),
    unique (tenant_id, doc_uuid, hold_id),
    foreign key (doc_uuid, version) references submission.submission (doc_uuid, version)
);
comment on column submission.amendment_hold.tenant_id is 'class: operational';
comment on column submission.amendment_hold.doc_uuid is 'class: operational';
comment on column submission.amendment_hold.version is 'class: operational';
comment on column submission.amendment_hold.hold_id is 'class: operational';
comment on column submission.amendment_hold.entity_ref is 'class: operational';
comment on column submission.amendment_hold.code is 'class: operational';
comment on column submission.amendment_hold.raised_at is 'class: operational';

alter table submission.amendment_hold enable row level security;
alter table submission.amendment_hold force row level security;
create policy amendment_hold_tenant_isolation on submission.amendment_hold
    using      (tenant_id = (select submission.bound_tenant()))
    with check (tenant_id = (select submission.bound_tenant()));
grant select, insert on submission.amendment_hold to submission_runtime;
