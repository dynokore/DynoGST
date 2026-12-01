-- INV-T-31383 (INV-REQ-489 behaviour 5, owner ruling r1201b): a dry run of a pack type that has never been in force
-- completes as a first version with no baseline. This migration marks such a run, drops the first-version basis for
-- approval once the type is in force, and lets the database arm at most one first-version reviewed version per type.

-- 1. The mark. A first-version run shows the candidate content, so it has no change figure other than 0 (or none).
alter table rules.dry_run_delta add column first_version boolean not null default false;
alter table rules.dry_run_delta add constraint dry_run_delta_first_version_no_change
    check (not first_version or changed_count is null or changed_count = 0);

-- 2. Whether the first-version basis of a version has lapsed on a date: the version has a COMPLETE run, all its
-- COMPLETE runs are first version, and a platform REGULATORY row of the type is ARMED or SUPERSEDED and in effect
-- from p_on or earlier. Platform binding only; no tenant value leaves the function.
create function rules.first_version_basis_lapsed(p_pack_type text, p_pack_version text, p_on date)
    returns boolean
language plpgsql stable security definer set search_path = pg_catalog, rules, pg_temp as $$
begin
    if p_pack_type is null or p_pack_version is null or p_on is null then
        raise exception 'the pack type, the pack version and the date are required' using errcode = '22004';
    end if;
    if (select rules.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the first-version basis is read under the platform tenant only' using errcode = '42501';
    end if;
    return exists (select 1 from rules.dry_run_delta d
                       where d.pack_type = p_pack_type and d.pack_version = p_pack_version and d.state = 'COMPLETE')
        and not exists (select 1 from rules.dry_run_delta d
                       where d.pack_type = p_pack_type and d.pack_version = p_pack_version and d.state = 'COMPLETE'
                           and not d.first_version)
        and exists (select 1 from rules.pack_registry r
                       where r.pack_type = p_pack_type and r.tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid
                           and r.layer = 'REGULATORY' and r.status in ('ARMED', 'SUPERSEDED')
                           and r.effective_from <= p_on);
end
$$;

-- 3. The arming guard: true when the version is first-version reviewed only and another version of the type is
-- already ARMED or SUPERSEDED. It reads no date.
create function rules.first_version_arm_refused(p_pack_type text, p_pack_version text)
    returns boolean
language plpgsql stable security definer set search_path = pg_catalog, rules, pg_temp as $$
begin
    if p_pack_type is null or p_pack_version is null then
        raise exception 'the pack type and the pack version are required' using errcode = '22004';
    end if;
    if (select rules.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the first-version arming guard is read under the platform tenant only' using errcode = '42501';
    end if;
    return exists (select 1 from rules.dry_run_delta d
                       where d.pack_type = p_pack_type and d.pack_version = p_pack_version and d.state = 'COMPLETE')
        and not exists (select 1 from rules.dry_run_delta d
                       where d.pack_type = p_pack_type and d.pack_version = p_pack_version and d.state = 'COMPLETE'
                           and not d.first_version)
        and exists (select 1 from rules.pack_registry r
                       where r.pack_type = p_pack_type and r.pack_version <> p_pack_version
                           and r.tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid
                           and r.layer = 'REGULATORY' and r.status in ('ARMED', 'SUPERSEDED'));
end
$$;

-- 4. The arming write, as in V202611151000 with one addition: a transaction-level advisory lock per pack type is
-- taken before the status update, and the guard is read in a later statement (a new snapshot under read committed),
-- so two concurrent first-version armings of one type cannot both pass.
create or replace function rules.arm_platform_pack(p_pack_type text, p_pack_version text, p_tenant_ids uuid[],
    p_reviewed boolean[], p_decided_on date[])
    returns void
language plpgsql security definer set search_path = pg_catalog, rules, pg_temp as $$
declare
    v_actor text := (select rules.bound_actor());
    v_refused boolean;
begin
    if (select rules.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'a platform pack is armed under the platform tenant only' using errcode = '42501';
    end if;
    if v_actor is null or v_actor ~ '^\s*$|[[:cntrl:]]' then
        raise exception 'the bound actor is not set: arming a platform pack records its actor' using errcode = '42501';
    end if;
    if p_tenant_ids is null or p_reviewed is null or p_decided_on is null
        or cardinality(p_tenant_ids) <> cardinality(p_reviewed) or cardinality(p_tenant_ids) <> cardinality(p_decided_on)
        or array_position(p_tenant_ids, null) is not null or array_position(p_reviewed, null) is not null
        or array_position(p_decided_on, null) is not null then
        raise exception 'the review rows are a list of tenants with one reviewed flag and one date each'
            using errcode = '22023';
    end if;
    if current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'a platform pack is armed under read committed only' using errcode = '25000';
    end if;
    perform pg_advisory_xact_lock(hashtextextended('rules.arm_platform_pack:' || p_pack_type, 0));
    select rules.first_version_arm_refused(p_pack_type, p_pack_version) into v_refused;
    if v_refused then
        raise exception 'another version of the pack type is already armed: a first-version reviewed version is not armed'
            using errcode = 'RB001';
    end if;
    update rules.pack_registry set status = 'ARMED'
        where pack_type = p_pack_type and pack_version = p_pack_version
            and tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid and status in ('APPROVED', 'ACKNOWLEDGED');
    if not found then
        raise exception 'no APPROVED or ACKNOWLEDGED platform pack version to arm' using errcode = '02000';
    end if;
    insert into rules.pack_activation_review (tenant_id, pack_type, pack_version, reviewed, decided_on)
        select t.tenant_id, p_pack_type, p_pack_version, t.reviewed, t.decided_on
            from unnest(p_tenant_ids, p_reviewed, p_decided_on) as t(tenant_id, reviewed, decided_on);
end
$$;

grant create on schema rules to rules_sys;
alter function rules.first_version_basis_lapsed(text, text, date) owner to rules_sys;
alter function rules.first_version_arm_refused(text, text) owner to rules_sys;
alter function rules.arm_platform_pack(text, text, uuid[], boolean[], date[]) owner to rules_sys;
revoke create on schema rules from rules_sys;
revoke execute on function rules.first_version_basis_lapsed(text, text, date) from public;
revoke execute on function rules.first_version_arm_refused(text, text) from public;
revoke execute on function rules.arm_platform_pack(text, text, uuid[], boolean[], date[]) from public;
grant execute on function rules.first_version_basis_lapsed(text, text, date) to rules_runtime;
grant execute on function rules.first_version_arm_refused(text, text) to rules_runtime;
grant execute on function rules.arm_platform_pack(text, text, uuid[], boolean[], date[]) to rules_runtime;
