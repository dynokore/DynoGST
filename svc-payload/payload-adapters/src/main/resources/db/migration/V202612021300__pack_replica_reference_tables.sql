-- V202612021300__pack_replica_reference_tables.sql (INV-T-30671; INV-REQ-854, INV-AC-30670)
-- The three pack replica tables are of tenancy class REFERENCE (INV-ADR-3968 item 4a). The packs are operator-maintained
-- and delivered under the platform tenant (svc-rules builds the event context with TenantId.PLATFORM), so every row is a
-- row of the platform tenant (a check) and a signed binding of any tenant reads those rows. The runtime login holds
-- select only (least privilege, NIST SP 800-53 AC-6); every write is one of the definer functions below, which answer
-- the platform binding only. Static SQL only. No earlier migration is edited and no row is moved: a database that
-- holds a row of another tenant fails this migration (no go-live yet, so there is no data step).

alter table payload.pack_identity
    add constraint pack_identity_platform_only check (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
alter table payload.mde_pack_replica
    add constraint mde_pack_replica_platform_only check (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
alter table payload.rule_pack_replica
    add constraint rule_pack_replica_platform_only check (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);

CREATE POLICY platform_rows_read ON payload.pack_identity FOR SELECT
    USING ((select payload.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
CREATE POLICY platform_rows_read ON payload.mde_pack_replica FOR SELECT
    USING ((select payload.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
CREATE POLICY platform_rows_read ON payload.rule_pack_replica FOR SELECT
    USING ((select payload.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);

-- the runtime login held insert (table level) and update (active) (column level) on main: both are revoked, and every
-- other write right with them
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON payload.pack_identity FROM payload_runtime;
REVOKE INSERT, DELETE, TRUNCATE ON payload.mde_pack_replica FROM payload_runtime;
REVOKE UPDATE (active) ON payload.mde_pack_replica FROM payload_runtime;
REVOKE INSERT, DELETE, TRUNCATE ON payload.rule_pack_replica FROM payload_runtime;
REVOKE UPDATE (active) ON payload.rule_pack_replica FROM payload_runtime;
grant select on payload.pack_identity, payload.mde_pack_replica, payload.rule_pack_replica to payload_runtime;

-- RulePackActivated carries no pack type: the type of every pack identifier is recorded once and never changed.
create function payload.record_pack_identity(p_pack_identifier text, p_pack_type text)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, payload, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select payload.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_type is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into payload.pack_identity (tenant_id, pack_identifier, pack_type)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_type)
    on conflict (tenant_id, pack_identifier) do nothing;
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

create function payload.store_mde_pack_version(p_pack_identifier text, p_pack_version text, p_contents jsonb)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, payload, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select payload.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_contents is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into payload.mde_pack_replica (tenant_id, pack_identifier, pack_version, contents)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_contents)
    on conflict (tenant_id, pack_identifier, pack_version) do nothing;
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

-- Exactly one version is active: the target is set and every other row cleared in one statement. A pair that is not
-- staged is never invented (it would clear the active version): SQLSTATE 55000, so the inbox retries it.
create function payload.activate_mde_pack_version(p_pack_identifier text, p_pack_version text)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, payload, pg_temp as $$
declare
    v_changed bigint;
begin
    if (select payload.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    if not exists (select 1 from payload.mde_pack_replica
                   where tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid
                     and pack_identifier = p_pack_identifier and pack_version = p_pack_version) then
        raise exception 'the pack version is not staged yet' using errcode = '55000';
    end if;
    update payload.mde_pack_replica
       set active = (pack_identifier = p_pack_identifier and pack_version = p_pack_version)
     where tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid
       and active is distinct from (pack_identifier = p_pack_identifier and pack_version = p_pack_version);
    get diagnostics v_changed = row_count;
    return v_changed > 0;
end
$$;

create function payload.store_rule_pack_version(
    p_pack_type text, p_pack_identifier text, p_pack_version text, p_contents jsonb)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, payload, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select payload.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_type is null or p_pack_identifier is null or p_pack_version is null or p_contents is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into payload.rule_pack_replica (tenant_id, pack_type, pack_identifier, pack_version, contents)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_type, p_pack_identifier, p_pack_version, p_contents)
    on conflict (tenant_id, pack_type, pack_identifier, pack_version) do nothing;
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

-- Exactly one version per pack type is active. Two statements: the one-active index is not deferrable, so the old row
-- is cleared before the new one is set.
create function payload.activate_rule_pack_version(p_pack_type text, p_pack_identifier text, p_pack_version text)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, payload, pg_temp as $$
declare
    v_cleared bigint;
    v_set bigint;
begin
    if (select payload.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_type is null or p_pack_identifier is null or p_pack_version is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    if not exists (select 1 from payload.rule_pack_replica
                   where tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid and pack_type = p_pack_type
                     and pack_identifier = p_pack_identifier and pack_version = p_pack_version) then
        raise exception 'the pack version is not staged yet' using errcode = '55000';
    end if;
    update payload.rule_pack_replica set active = false
     where tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid and pack_type = p_pack_type and active
       and not (pack_identifier = p_pack_identifier and pack_version = p_pack_version);
    get diagnostics v_cleared = row_count;
    update payload.rule_pack_replica set active = true
     where tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid and pack_type = p_pack_type and not active
       and pack_identifier = p_pack_identifier and pack_version = p_pack_version;
    get diagnostics v_set = row_count;
    return v_cleared + v_set > 0;
end
$$;

-- The functions are owned by payload_sys (INV-ADR-3968 item 6a); its rights are those their statements need, under
-- the tenant policy of each table (ON CONFLICT and the existence checks read the key).
grant usage on schema payload to payload_sys;
grant select, insert on payload.pack_identity to payload_sys;
grant select, insert on payload.mde_pack_replica, payload.rule_pack_replica to payload_sys;
grant update (active) on payload.mde_pack_replica, payload.rule_pack_replica to payload_sys;
grant create on schema payload to payload_sys;
alter function payload.record_pack_identity(text, text) owner to payload_sys;
alter function payload.store_mde_pack_version(text, text, jsonb) owner to payload_sys;
alter function payload.activate_mde_pack_version(text, text) owner to payload_sys;
alter function payload.store_rule_pack_version(text, text, text, jsonb) owner to payload_sys;
alter function payload.activate_rule_pack_version(text, text, text) owner to payload_sys;
revoke create on schema payload from payload_sys;
revoke all on function payload.record_pack_identity(text, text) from public;
grant execute on function payload.record_pack_identity(text, text) to payload_runtime;
revoke all on function payload.store_mde_pack_version(text, text, jsonb) from public;
grant execute on function payload.store_mde_pack_version(text, text, jsonb) to payload_runtime;
revoke all on function payload.activate_mde_pack_version(text, text) from public;
grant execute on function payload.activate_mde_pack_version(text, text) to payload_runtime;
revoke all on function payload.store_rule_pack_version(text, text, text, jsonb) from public;
grant execute on function payload.store_rule_pack_version(text, text, text, jsonb) to payload_runtime;
revoke all on function payload.activate_rule_pack_version(text, text, text) from public;
grant execute on function payload.activate_rule_pack_version(text, text, text) to payload_runtime;
