-- V202610210820__create_job_tables.sql: platform-generated DDL (TPL-12); regenerate with GeneratedMigrationsTest, never edit by hand.
-- Generated: service-runtime's JobSchema.ddl("control_plane", "control_plane_runtime", "control_plane_sys") of the platform-libs-bom 0.103.0 train.
create table control_plane.shedlock (
    name varchar(255) not null primary key,
    lock_until timestamp not null,
    locked_at timestamp not null,
    locked_by varchar(255) not null
);
comment on table control_plane.shedlock is 'platform-scoped: no tenant data';
create table control_plane.job_run (
    tenant_id uuid not null,
    service text not null,
    job text not null,
    entity_ref text not null,
    tick timestamptz not null,
    trigger text not null check (trigger in ('SCHEDULED', 'MANUAL')),
    attempt integer not null check (attempt >= 1),
    status text not null check (status in ('IN_PROGRESS', 'SUCCEEDED', 'FAILED')),
    reason text,
    started_at timestamptz not null,
    finished_at timestamptz,
    duration_millis bigint check (duration_millis >= 0),
    primary key (tenant_id, service, job, entity_ref, tick, trigger, attempt)
);
create table control_plane.job_pause (
    tenant_id uuid not null,
    service text not null,
    job text not null,
    entity_ref text not null,
    paused_at timestamptz not null,
    paused_until timestamptz not null,
    ended_at timestamptz,
    check (paused_until > paused_at)
);
create unique index job_pause_open on control_plane.job_pause (tenant_id, service, job, entity_ref)
    where ended_at is null;
create table control_plane.job_retention (
    id boolean primary key default true check (id),
    job_window interval not null check (job_window > interval '0'),
    updated_at timestamptz not null default now()
);
comment on table control_plane.job_retention is 'platform-scoped: no tenant data';
revoke all on control_plane.job_retention from public;
ALTER TABLE control_plane.job_run ENABLE ROW LEVEL SECURITY;
ALTER TABLE control_plane.job_run FORCE ROW LEVEL SECURITY;
CREATE POLICY job_run_tenant_isolation ON control_plane.job_run
    USING      (tenant_id = (select control_plane.bound_tenant()))
    WITH CHECK (tenant_id = (select control_plane.bound_tenant()));
ALTER TABLE control_plane.job_pause ENABLE ROW LEVEL SECURITY;
ALTER TABLE control_plane.job_pause FORCE ROW LEVEL SECURITY;
CREATE POLICY job_pause_tenant_isolation ON control_plane.job_pause
    USING      (tenant_id = (select control_plane.bound_tenant()))
    WITH CHECK (tenant_id = (select control_plane.bound_tenant()));
grant usage on schema control_plane to control_plane_runtime;
grant select, insert, update on control_plane.shedlock to control_plane_runtime;
grant select, insert, update on control_plane.job_run to control_plane_runtime;
grant select, insert, update on control_plane.job_pause to control_plane_runtime;
grant usage on schema control_plane to control_plane_sys;
create policy job_run_sys_select on control_plane.job_run for select to control_plane_sys using (true);
create policy job_run_sys_purge on control_plane.job_run for delete to control_plane_sys using (status <> 'IN_PROGRESS');
create policy job_run_sys_purge_finished on control_plane.job_run as restrictive for delete to control_plane_sys
    using (status <> 'IN_PROGRESS');
grant select (tenant_id, service, job, entity_ref, tick, trigger, attempt, status, started_at)
    on control_plane.job_run to control_plane_sys;
grant delete on control_plane.job_run to control_plane_sys;
create policy job_pause_sys_select on control_plane.job_pause for select to control_plane_sys using (true);
create policy job_pause_sys_purge on control_plane.job_pause for delete to control_plane_sys using (true);
grant select (tenant_id, service, job, entity_ref, paused_at, paused_until, ended_at) on control_plane.job_pause to control_plane_sys;
grant delete on control_plane.job_pause to control_plane_sys;
grant select on control_plane.job_retention to control_plane_sys;
create function control_plane.job_run_in_progress(batch_size integer) returns jsonb
language plpgsql stable security definer set search_path = pg_catalog, control_plane, pg_temp as $$
begin
    if batch_size is null or batch_size < 1 or batch_size > 500 then
        raise exception 'batch size % is outside 1..500', batch_size using errcode = '22023';
    end if;
    return coalesce((
        select jsonb_agg(jsonb_build_object(
            'tenant_id', r.tenant_id, 'job', r.job, 'entity_ref', r.entity_ref, 'tick', r.tick,
            'trigger', r.trigger, 'attempt', r.attempt, 'started_at', r.started_at) order by r.started_at)
        from (select tenant_id, job, entity_ref, tick, trigger, attempt, started_at from control_plane.job_run
              where status = 'IN_PROGRESS' order by started_at limit batch_size) r
    ), '[]'::jsonb);
end
$$;
grant create on schema control_plane to control_plane_sys;
alter function control_plane.job_run_in_progress(integer) owner to control_plane_sys;
revoke all on function control_plane.job_run_in_progress(integer) from public;
grant execute on function control_plane.job_run_in_progress(integer) to control_plane_runtime;
revoke create on schema control_plane from control_plane_sys;
create function control_plane.job_state_purge_expired(batch_size integer) returns bigint
language plpgsql security definer set search_path = pg_catalog, control_plane, pg_temp as $$
declare
    v_window interval;
    v_cutoff timestamptz;
    runs bigint;
    pauses bigint;
begin
    if batch_size is null or batch_size < 1 or batch_size > 10000 then
        raise exception 'batch size % is outside 1..10000', batch_size using errcode = '22023';
    end if;
    select r.job_window into v_window from control_plane.job_retention r where r.id;
    if not found or v_window is null or v_window <= interval '0' then
        raise warning 'job retention row is missing: nothing is purged (INV-Q-4346)';
        return null;
    end if;
    v_cutoff := now() - v_window;
    delete from control_plane.job_run where (tenant_id, service, job, entity_ref, tick, trigger, attempt) in
        (select tenant_id, service, job, entity_ref, tick, trigger, attempt from control_plane.job_run
         where status <> 'IN_PROGRESS' and started_at < v_cutoff limit batch_size);
    get diagnostics runs = row_count;
    pauses := 0;
    if runs < batch_size then
        delete from control_plane.job_pause where coalesce(ended_at, paused_until) < v_cutoff
            and (tenant_id, service, job, entity_ref, paused_at) in
            (select tenant_id, service, job, entity_ref, paused_at from control_plane.job_pause
             where coalesce(ended_at, paused_until) < v_cutoff limit batch_size - runs);
        get diagnostics pauses = row_count;
    end if;
    return runs + pauses;
end
$$;
grant create on schema control_plane to control_plane_sys;
alter function control_plane.job_state_purge_expired(integer) owner to control_plane_sys;
revoke all on function control_plane.job_state_purge_expired(integer) from public;
grant execute on function control_plane.job_state_purge_expired(integer) to control_plane_runtime;
revoke create on schema control_plane from control_plane_sys;
create function control_plane.job_retention_window() returns interval
language sql stable security definer set search_path = pg_catalog, control_plane, pg_temp as $$
    select r.job_window from control_plane.job_retention r where r.id
$$;
grant create on schema control_plane to control_plane_sys;
alter function control_plane.job_retention_window() owner to control_plane_sys;
revoke all on function control_plane.job_retention_window() from public;
grant execute on function control_plane.job_retention_window() to control_plane_runtime;
revoke create on schema control_plane from control_plane_sys;
