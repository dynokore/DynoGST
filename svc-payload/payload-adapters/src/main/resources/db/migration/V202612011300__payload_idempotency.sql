-- V202612011300__payload_idempotency.sql (INV-T-30305; INV-AC-30304)
-- Generated: IdempotencySchema.ddl("payload", "payload_runtime", "payload_sys") of service-runtime of the BOM train
-- pinned in gradle/libs.versions.toml, the Idempotency-Key store of the payload servlets.
-- IdempotencyMigrationTest fails when this file differs from what the pinned module generates.
create table payload.idempotency_key (
    tenant_id uuid not null,
    principal text not null,
    idempotency_key uuid not null,
    fingerprint text not null,
    status integer not null check (status between 100 and 599),
    body text not null,
    created_at timestamptz not null,
    primary key (tenant_id, principal, idempotency_key)
);
grant usage on schema payload to payload_runtime;
grant select, insert on payload.idempotency_key to payload_runtime;
grant usage on schema payload to payload_sys;
ALTER TABLE payload.idempotency_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE payload.idempotency_key FORCE ROW LEVEL SECURITY;
CREATE POLICY idempotency_key_tenant_isolation ON payload.idempotency_key
    USING      (tenant_id = (select payload.bound_tenant()))
    WITH CHECK (tenant_id = (select payload.bound_tenant()));
create policy idempotency_key_sys_select on payload.idempotency_key for select to payload_sys using (true);
create policy idempotency_key_sys_purge on payload.idempotency_key for delete to payload_sys using (true);
grant select (tenant_id, principal, idempotency_key, created_at) on payload.idempotency_key to payload_sys;
grant delete on payload.idempotency_key to payload_sys;
create function payload.idempotency_key_purge_expired(cutoff timestamptz, batch_size integer) returns bigint
language plpgsql security definer set search_path = pg_catalog, payload, pg_temp as $$
declare
    deleted bigint;
begin
    if cutoff is null or cutoff > now() - interval '24 hours' then
        raise exception 'cut-off % is later than the retention floor', cutoff using errcode = '22023';
    end if;
    if batch_size is null or batch_size < 1 or batch_size > 10000 then
        raise exception 'batch size % is outside 1..10000', batch_size using errcode = '22023';
    end if;
    delete from payload.idempotency_key where (tenant_id, principal, idempotency_key) in
        (select tenant_id, principal, idempotency_key from payload.idempotency_key
         where created_at < cutoff limit batch_size);
    get diagnostics deleted = row_count;
    return deleted;
end
$$;
grant create on schema payload to payload_sys;
alter function payload.idempotency_key_purge_expired(timestamptz, integer) owner to payload_sys;
revoke all on function payload.idempotency_key_purge_expired(timestamptz, integer) from public;
grant execute on function payload.idempotency_key_purge_expired(timestamptz, integer) to payload_runtime;
revoke create on schema payload from payload_sys;
