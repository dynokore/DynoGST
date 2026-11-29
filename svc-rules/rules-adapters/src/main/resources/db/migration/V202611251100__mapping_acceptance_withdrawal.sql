-- INV-T-28440 (INV-REQ-729 behaviour 4, owner ruling UI-14 A, INV-AC-28444): the insert-only record that marks one
-- acceptance of one entry withdrawn. The acceptance row is kept; an acceptance is in force when no withdrawal record
-- carries its own accepted_at, so a later acceptance of the same entry (a new accepted_at) is in force again.
-- withdrawn_by is the user ID of the acting user, never a role (INV-Q-10647). Insert and select only (NIST SP 800-53 AU-9).
create table rules.mapping_acceptance_withdrawal (
    tenant_id    uuid        not null,
    pack_type    text        not null,
    pack_version text        not null,
    entry_id     text        not null check (entry_id !~ '^\s*$'),
    accepted_at  timestamptz not null,
    withdrawn_by text        not null check (withdrawn_by !~ '^\s*$|[[:cntrl:]]'),
    withdrawn_at timestamptz not null default clock_timestamp(),
    primary key (pack_type, tenant_id, pack_version, entry_id, accepted_at),
    foreign key (pack_type, tenant_id, pack_version, entry_id)
        references rules.pack_entry_source (pack_type, tenant_id, pack_version, entry_id)
);

alter table rules.mapping_acceptance_withdrawal enable row level security;
alter table rules.mapping_acceptance_withdrawal force row level security;

create policy mapping_acceptance_withdrawal_tenant_read on rules.mapping_acceptance_withdrawal for select
    using (tenant_id = (select rules.bound_tenant()));
create policy mapping_acceptance_withdrawal_tenant_insert on rules.mapping_acceptance_withdrawal for insert
    with check (tenant_id = (select rules.bound_tenant()));

revoke all on rules.mapping_acceptance_withdrawal from public;
grant select, insert on rules.mapping_acceptance_withdrawal to rules_runtime;
