-- V202612011300__submission_idempotency.sql (INV-T-30296; INV-AC-30295)
-- Generated: IdempotencySchema.ddl("submission", "submission_runtime", "submission_sys") of service-runtime of
-- the BOM train pinned in gradle/libs.versions.toml, the Idempotency-Key store of the submission servlets.
-- IdempotencyMigrationTest fails when this file differs from what the pinned module generates.
create table submission.idempotency_key (
    tenant_id uuid not null,
    principal text not null,
    idempotency_key uuid not null,
    fingerprint text not null,
    status integer not null check (status between 100 and 599),
    body text not null,
    created_at timestamptz not null,
    primary key (tenant_id, principal, idempotency_key)
);
grant usage on schema submission to submission_runtime;
grant select, insert on submission.idempotency_key to submission_runtime;
grant usage on schema submission to submission_sys;
ALTER TABLE submission.idempotency_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE submission.idempotency_key FORCE ROW LEVEL SECURITY;
CREATE POLICY idempotency_key_tenant_isolation ON submission.idempotency_key
    USING      (tenant_id = (select submission.bound_tenant()))
    WITH CHECK (tenant_id = (select submission.bound_tenant()));
create policy idempotency_key_sys_select on submission.idempotency_key for select to submission_sys using (true);
create policy idempotency_key_sys_purge on submission.idempotency_key for delete to submission_sys using (true);
grant select (tenant_id, principal, idempotency_key, created_at) on submission.idempotency_key to submission_sys;
grant delete on submission.idempotency_key to submission_sys;
create function submission.idempotency_key_purge_expired(cutoff timestamptz, batch_size integer) returns bigint
language plpgsql security definer set search_path = pg_catalog, submission, pg_temp as $$
declare
    deleted bigint;
begin
    if cutoff is null or cutoff > now() - interval '24 hours' then
        raise exception 'cut-off % is later than the retention floor', cutoff using errcode = '22023';
    end if;
    if batch_size is null or batch_size < 1 or batch_size > 10000 then
        raise exception 'batch size % is outside 1..10000', batch_size using errcode = '22023';
    end if;
    delete from submission.idempotency_key where (tenant_id, principal, idempotency_key) in
        (select tenant_id, principal, idempotency_key from submission.idempotency_key
         where created_at < cutoff limit batch_size);
    get diagnostics deleted = row_count;
    return deleted;
end
$$;
grant create on schema submission to submission_sys;
alter function submission.idempotency_key_purge_expired(timestamptz, integer) owner to submission_sys;
revoke all on function submission.idempotency_key_purge_expired(timestamptz, integer) from public;
grant execute on function submission.idempotency_key_purge_expired(timestamptz, integer) to submission_runtime;
revoke create on schema submission from submission_sys;
