SET lock_timeout = '5s';

-- INV-T-29877, INV-REQ-980, INV-AC-29876: the facts of the exception ageing report that were not stored. One row per
-- time a version is set REJECTED or DEAD_LETTERED, appended in the transaction of that state change; the runtime role
-- may only select and insert (NIST SP 800-53 AU-9). period_ref is null when the document had no register entry and no
-- provisional entry. The SUB-017 hold row gains the period of the document, written by its insert.
-- Additive: one table is created and one nullable column is added. No backfill: no value is guessed.
-- Rollback: forward only (a later migration); an earlier release names neither the table nor the column.
create table submission.version_failure (
    seq bigint generated always as identity primary key,
    tenant_id uuid not null,
    doc_uuid text not null,
    version integer not null check (version >= 1),
    state text not null check (state in ('REJECTED', 'DEAD_LETTERED')),
    code text not null,
    entity_ref text not null,
    period_ref text,
    raised_at timestamptz not null
);

comment on column submission.version_failure.seq is 'class: operational';
comment on column submission.version_failure.tenant_id is 'class: operational';
comment on column submission.version_failure.doc_uuid is 'class: operational';
comment on column submission.version_failure.version is 'class: operational';
comment on column submission.version_failure.state is 'class: operational';
comment on column submission.version_failure.code is 'class: operational';
comment on column submission.version_failure.entity_ref is 'class: operational';
comment on column submission.version_failure.period_ref is 'class: operational';
comment on column submission.version_failure.raised_at is 'class: operational';

alter table submission.version_failure enable row level security;
alter table submission.version_failure force row level security;
create policy version_failure_tenant_isolation on submission.version_failure
    using      (tenant_id = (select submission.bound_tenant()))
    with check (tenant_id = (select submission.bound_tenant()));
grant select, insert on submission.version_failure to submission_runtime;

alter table submission.prior_solution_hold add column period_ref text;
comment on column submission.prior_solution_hold.period_ref is 'class: operational';
