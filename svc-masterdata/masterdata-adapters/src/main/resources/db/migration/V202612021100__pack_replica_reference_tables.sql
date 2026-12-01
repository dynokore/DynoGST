-- INV-T-30673 (INV-REQ-854; INV-ADR-3968 item 4a, NIST SP 800-53 AC-6, OWASP ASVS V4). The scope pack replica is operator
-- maintained and delivered under the platform tenant (RulePackStaged and RulePackActivated carry TenantId.PLATFORM), so
-- every row is a row of the platform tenant (a check). Both tables become tenancy class REFERENCE: a signed binding of any
-- tenant reads the platform rows, and every write is one of the definer functions below, which answer the platform binding
-- only. The runtime login keeps select only. No row is moved or deleted: a database that holds a row of another tenant
-- fails this migration (there is no go-live yet). Static SQL only.

alter table masterdata.scope_pack_version
    add constraint scope_pack_version_platform_rows check (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
alter table masterdata.scope_pack_activation
    add constraint scope_pack_activation_platform_rows check (tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);

CREATE POLICY platform_rows_read ON masterdata.scope_pack_version FOR SELECT
    USING ((select masterdata.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON masterdata.scope_pack_version FROM masterdata_runtime;
grant select on masterdata.scope_pack_version to masterdata_runtime;

CREATE POLICY platform_rows_read ON masterdata.scope_pack_activation FOR SELECT
    USING ((select masterdata.bound_tenant()) IS NOT NULL AND tenant_id = 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid);
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON masterdata.scope_pack_activation FROM masterdata_runtime;
grant select on masterdata.scope_pack_activation to masterdata_runtime;

create function masterdata.store_scope_pack_version(
    p_pack_identifier text, p_pack_version text, p_exchange_rate_sources text, p_recorded_at timestamptz)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, masterdata, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select masterdata.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the scope pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_exchange_rate_sources is null
       or p_recorded_at is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into masterdata.scope_pack_version (tenant_id, pack_identifier, pack_version, exchange_rate_sources,
        recorded_at)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_exchange_rate_sources,
        p_recorded_at)
    on conflict (tenant_id, pack_identifier, pack_version) do nothing;
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

create function masterdata.store_scope_pack_activation(
    p_pack_identifier text, p_pack_version text, p_effective_from date, p_recorded_at timestamptz)
    returns boolean
language plpgsql security definer set search_path = pg_catalog, masterdata, pg_temp as $$
declare
    v_inserted bigint;
begin
    if (select masterdata.bound_tenant()) is distinct from 'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid then
        raise exception 'the scope pack replica is written under the platform binding only' using errcode = '42501';
    end if;
    if p_pack_identifier is null or p_pack_version is null or p_effective_from is null or p_recorded_at is null then
        raise exception 'every argument is required' using errcode = '22004';
    end if;
    insert into masterdata.scope_pack_activation (tenant_id, pack_identifier, pack_version, effective_from,
        recorded_at)
    values ('ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid, p_pack_identifier, p_pack_version, p_effective_from,
        p_recorded_at)
    on conflict (tenant_id, pack_identifier, pack_version) do nothing;
    get diagnostics v_inserted = row_count;
    return v_inserted = 1;
end
$$;

-- The functions are owned by masterdata_sys; its rights are those their statements need (ON CONFLICT reads the key),
-- under the tenant policy of each table.
grant select, insert on masterdata.scope_pack_version, masterdata.scope_pack_activation to masterdata_sys;
grant create on schema masterdata to masterdata_sys;
alter function masterdata.store_scope_pack_version(text, text, text, timestamptz) owner to masterdata_sys;
alter function masterdata.store_scope_pack_activation(text, text, date, timestamptz) owner to masterdata_sys;
revoke create on schema masterdata from masterdata_sys;
revoke all on function masterdata.store_scope_pack_version(text, text, text, timestamptz) from public;
grant execute on function masterdata.store_scope_pack_version(text, text, text, timestamptz) to masterdata_runtime;
revoke all on function masterdata.store_scope_pack_activation(text, text, date, timestamptz) from public;
grant execute on function masterdata.store_scope_pack_activation(text, text, date, timestamptz) to masterdata_runtime;
