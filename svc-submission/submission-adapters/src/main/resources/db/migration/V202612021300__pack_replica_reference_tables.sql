SET lock_timeout = '5s';

-- INV-T-30679, INV-REQ-854, INV-AC-30677: the calendar pack replica tables become tenancy class REFERENCE
-- (INV-ADR-3968 item 4a), the shape of the breach terms replica of evidence-svc (INV-T-29320). The packs are
-- operator-maintained and their events carry the platform tenant, so every row is a platform row (a check). A signed
-- binding of any tenant reads the platform rows; every write is one of the two definer functions below, which answer
-- the platform binding only. The runtime login keeps select only (least privilege, NIST SP 800-53 AC-6). Static SQL.
-- A database that holds a row of another tenant fails this migration; there is no go-live data to move.
alter table submission.calendar_pack_version
    add constraint calendar_pack_version_platform_row
    check (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
alter table submission.calendar_pack_activation
    add constraint calendar_pack_activation_platform_row
    check (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);

create policy platform_rows_read on submission.calendar_pack_version for select
    using ((select submission.bound_tenant()) is not null and tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
revoke insert, update, delete, truncate on submission.calendar_pack_version from submission_runtime;
grant select on submission.calendar_pack_version to submission_runtime;

create policy platform_rows_read on submission.calendar_pack_activation for select
    using ((select submission.bound_tenant()) is not null and tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
revoke insert, update, delete, truncate on submission.calendar_pack_activation from submission_runtime;
grant select on submission.calendar_pack_activation to submission_runtime;

-- First row of an identifier and version wins; the result is true when this call inserted the row.
create function submission.store_calendar_pack_version(
    p_pack_identifier text, p_pack_version text, p_margin_value integer, p_margin_unit text)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, submission, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select submission.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the calendar pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null then
        raise exception 'the pack identifier and version are required' using errcode = '22004';
    end if;
    insert into submission.calendar_pack_version (tenant_id, pack_identifier, pack_version, margin_value, margin_unit)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_margin_value,
        p_margin_unit)
    on conflict do nothing; -- no conflict target: naming the key would need select on the table
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

create function submission.record_calendar_pack_activation(
    p_pack_identifier text, p_pack_version text, p_effective_from date)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, submission, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select submission.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the calendar pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_effective_from is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into submission.calendar_pack_activation (tenant_id, pack_identifier, pack_version, effective_from)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_effective_from)
    on conflict do nothing;
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

-- The functions are owned by submission_sys; its rights are those their statements need, under the tenant policy.
grant insert on submission.calendar_pack_version, submission.calendar_pack_activation to submission_sys;
grant create on schema submission to submission_sys;
alter function submission.store_calendar_pack_version(text, text, integer, text) owner to submission_sys;
alter function submission.record_calendar_pack_activation(text, text, date) owner to submission_sys;
revoke create on schema submission from submission_sys;
revoke all on function submission.store_calendar_pack_version(text, text, integer, text) from public;
grant execute on function submission.store_calendar_pack_version(text, text, integer, text) to submission_runtime;
revoke all on function submission.record_calendar_pack_activation(text, text, date) from public;
grant execute on function submission.record_calendar_pack_activation(text, text, date) to submission_runtime;
