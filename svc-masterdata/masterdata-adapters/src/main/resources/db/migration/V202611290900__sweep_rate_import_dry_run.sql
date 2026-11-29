SET lock_timeout = '5s';

-- INV-T-29739, INV-REQ-506 / API-17: the stale-record sweep (V202611071020, last created by V202611091200) also finds
-- the tenants that hold a stale RUNNING rate-file dry run (V202611260900).
create policy stale_record_sys_select on masterdata.rate_import_dry_run for select to masterdata_sys using (true);
grant select (tenant_id, state, started_at) on masterdata.rate_import_dry_run to masterdata_sys;

drop function masterdata.stale_record_tenants(timestamptz);
create function masterdata.stale_record_tenants(p_before timestamptz)
returns table (stale_tenant uuid)
language sql stable security definer set search_path = pg_catalog, masterdata, pg_temp as $$
    select r.tenant_id from masterdata.gap_report r where r.state = 'RUNNING' and r.started_at < p_before
    union
    select r.tenant_id from masterdata.counterparty_import_dry_run r where r.state = 'RUNNING' and r.started_at < p_before
    union
    select r.tenant_id from masterdata.counterparty_import r where r.state = 'RUNNING' and r.started_at < p_before
    union
    select r.tenant_id from masterdata.rate_import r where r.state = 'RUNNING' and r.started_at < p_before
    union
    select r.tenant_id from masterdata.rate_import_dry_run r where r.state = 'RUNNING' and r.started_at < p_before
$$;
grant create on schema masterdata to masterdata_sys;
alter function masterdata.stale_record_tenants(timestamptz) owner to masterdata_sys;
revoke create on schema masterdata from masterdata_sys;
revoke all on function masterdata.stale_record_tenants(timestamptz) from public;
revoke all on function masterdata.stale_record_tenants(timestamptz) from masterdata_sys;
grant execute on function masterdata.stale_record_tenants(timestamptz) to masterdata_runtime;
