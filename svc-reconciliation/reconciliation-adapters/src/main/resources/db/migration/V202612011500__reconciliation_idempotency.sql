-- V202612011500__reconciliation_idempotency.sql (INV-T-30314; INV-AC-30313)
-- Generated: IdempotencySchema.ddl("reconciliation", "reconciliation_runtime", "reconciliation_sys") of service-runtime of
-- the BOM train pinned in gradle/libs.versions.toml, the Idempotency-Key store of the reconciliation servlets.
-- IdempotencyMigrationTest fails when this file differs from what the pinned module generates.
create table reconciliation.idempotency_key (
    tenant_id uuid not null,
    principal text not null,
    idempotency_key uuid not null,
    fingerprint text not null,
    status integer not null check (status between 100 and 599),
    body text not null,
    created_at timestamptz not null,
    primary key (tenant_id, principal, idempotency_key)
);
grant usage on schema reconciliation to reconciliation_runtime;
grant select, insert on reconciliation.idempotency_key to reconciliation_runtime;
grant usage on schema reconciliation to reconciliation_sys;
ALTER TABLE reconciliation.idempotency_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE reconciliation.idempotency_key FORCE ROW LEVEL SECURITY;
CREATE POLICY idempotency_key_tenant_isolation ON reconciliation.idempotency_key
    USING      (tenant_id = (select reconciliation.bound_tenant()))
    WITH CHECK (tenant_id = (select reconciliation.bound_tenant()));
create policy idempotency_key_sys_select on reconciliation.idempotency_key for select to reconciliation_sys using (true);
create policy idempotency_key_sys_purge on reconciliation.idempotency_key for delete to reconciliation_sys using (true);
grant select (tenant_id, principal, idempotency_key, created_at) on reconciliation.idempotency_key to reconciliation_sys;
grant delete on reconciliation.idempotency_key to reconciliation_sys;
create function reconciliation.idempotency_key_purge_expired(cutoff timestamptz, batch_size integer) returns bigint
language plpgsql security definer set search_path = pg_catalog, reconciliation, pg_temp as $$
declare
    deleted bigint;
begin
    if cutoff is null or cutoff > now() - interval '24 hours' then
        raise exception 'cut-off % is later than the retention floor', cutoff using errcode = '22023';
    end if;
    if batch_size is null or batch_size < 1 or batch_size > 10000 then
        raise exception 'batch size % is outside 1..10000', batch_size using errcode = '22023';
    end if;
    delete from reconciliation.idempotency_key where (tenant_id, principal, idempotency_key) in
        (select tenant_id, principal, idempotency_key from reconciliation.idempotency_key
         where created_at < cutoff limit batch_size);
    get diagnostics deleted = row_count;
    return deleted;
end
$$;
grant create on schema reconciliation to reconciliation_sys;
alter function reconciliation.idempotency_key_purge_expired(timestamptz, integer) owner to reconciliation_sys;
revoke all on function reconciliation.idempotency_key_purge_expired(timestamptz, integer) from public;
grant execute on function reconciliation.idempotency_key_purge_expired(timestamptz, integer) to reconciliation_runtime;
revoke create on schema reconciliation from reconciliation_sys;
