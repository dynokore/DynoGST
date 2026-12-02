-- V202612021200 (INV-T-30675; INV-REQ-854, INV-AC-30674): the four pack replica tables become tenancy class REFERENCE
-- (INV-ADR-3968 item 4a). RulePackStaged and RulePackActivated are operator-maintained platform events, delivered under
-- the platform tenant, so every row is a row of the platform tenant (a check) and a signed binding of any tenant reads
-- it. The runtime login holds select only (least privilege, NIST SP 800-53 AC-6); every write is one of the definer
-- functions below, which answer the platform binding only. The shape of the breach terms replica of svc-evidence (V33).
-- No row is moved or deleted: a database that holds a row of another tenant fails the check, there is no go-live yet.
SET lock_timeout = '5s';

ALTER TABLE tenancy.scope_pack_version ADD CONSTRAINT scope_pack_version_platform_only CHECK (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
CREATE POLICY platform_rows_read ON tenancy.scope_pack_version FOR SELECT
    USING ((select tenancy.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON tenancy.scope_pack_version FROM tenancy_runtime;
GRANT SELECT ON tenancy.scope_pack_version TO tenancy_runtime;

ALTER TABLE tenancy.scope_pack_activation ADD CONSTRAINT scope_pack_activation_platform_only CHECK (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
CREATE POLICY platform_rows_read ON tenancy.scope_pack_activation FOR SELECT
    USING ((select tenancy.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON tenancy.scope_pack_activation FROM tenancy_runtime;
GRANT SELECT ON tenancy.scope_pack_activation TO tenancy_runtime;

ALTER TABLE tenancy.calendar_pack_version ADD CONSTRAINT calendar_pack_version_platform_only CHECK (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
CREATE POLICY platform_rows_read ON tenancy.calendar_pack_version FOR SELECT
    USING ((select tenancy.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON tenancy.calendar_pack_version FROM tenancy_runtime;
GRANT SELECT ON tenancy.calendar_pack_version TO tenancy_runtime;

ALTER TABLE tenancy.calendar_pack_activation ADD CONSTRAINT calendar_pack_activation_platform_only CHECK (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
CREATE POLICY platform_rows_read ON tenancy.calendar_pack_activation FOR SELECT
    USING ((select tenancy.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON tenancy.calendar_pack_activation FROM tenancy_runtime;
GRANT SELECT ON tenancy.calendar_pack_activation TO tenancy_runtime;

create function tenancy.store_scope_pack_version(
    p_pack_identifier text, p_pack_version text, p_exchange_rate_sources text, p_recorded_at timestamptz)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, tenancy, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select tenancy.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_exchange_rate_sources is null or p_recorded_at is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into tenancy.scope_pack_version (tenant_id, pack_identifier, pack_version, exchange_rate_sources, recorded_at)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_exchange_rate_sources, p_recorded_at)
    on conflict do nothing; -- no conflict target: naming the key would need select on the table
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

create function tenancy.record_scope_pack_activation(
    p_pack_identifier text, p_pack_version text, p_effective_from date, p_recorded_at timestamptz)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, tenancy, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select tenancy.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_effective_from is null or p_recorded_at is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into tenancy.scope_pack_activation (tenant_id, pack_identifier, pack_version, effective_from, recorded_at)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_effective_from, p_recorded_at)
    on conflict do nothing; -- no conflict target: naming the key would need select on the table
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

create function tenancy.store_calendar_pack_version(
    p_pack_identifier text, p_pack_version text, p_min_engine_version text, p_payload text, p_recorded_at timestamptz)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, tenancy, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select tenancy.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_min_engine_version is null or p_payload is null or p_recorded_at is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into tenancy.calendar_pack_version (tenant_id, pack_identifier, pack_version, min_engine_version, payload, recorded_at)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_min_engine_version, p_payload, p_recorded_at)
    on conflict do nothing; -- no conflict target: naming the key would need select on the table
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

create function tenancy.record_calendar_pack_activation(
    p_pack_identifier text, p_pack_version text, p_effective_from date, p_recorded_at timestamptz)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, tenancy, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select tenancy.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_effective_from is null or p_recorded_at is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into tenancy.calendar_pack_activation (tenant_id, pack_identifier, pack_version, effective_from, recorded_at)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_effective_from, p_recorded_at)
    on conflict do nothing; -- no conflict target: naming the key would need select on the table
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

-- The functions are owned by tenancy_sys (INV-ADR-3968 item 6a); its rights are the insert their statements need.
grant insert on tenancy.scope_pack_version, tenancy.scope_pack_activation,
    tenancy.calendar_pack_version, tenancy.calendar_pack_activation to tenancy_sys;
grant create on schema tenancy to tenancy_sys;
alter function tenancy.store_scope_pack_version(text, text, text, timestamptz) owner to tenancy_sys;
alter function tenancy.record_scope_pack_activation(text, text, date, timestamptz) owner to tenancy_sys;
alter function tenancy.store_calendar_pack_version(text, text, text, text, timestamptz) owner to tenancy_sys;
alter function tenancy.record_calendar_pack_activation(text, text, date, timestamptz) owner to tenancy_sys;
revoke create on schema tenancy from tenancy_sys;
revoke all on function tenancy.store_scope_pack_version(text, text, text, timestamptz) from public;
grant execute on function tenancy.store_scope_pack_version(text, text, text, timestamptz) to tenancy_runtime;
revoke all on function tenancy.record_scope_pack_activation(text, text, date, timestamptz) from public;
grant execute on function tenancy.record_scope_pack_activation(text, text, date, timestamptz) to tenancy_runtime;
revoke all on function tenancy.store_calendar_pack_version(text, text, text, text, timestamptz) from public;
grant execute on function tenancy.store_calendar_pack_version(text, text, text, text, timestamptz) to tenancy_runtime;
revoke all on function tenancy.record_calendar_pack_activation(text, text, date, timestamptz) from public;
grant execute on function tenancy.record_calendar_pack_activation(text, text, date, timestamptz) to tenancy_runtime;
