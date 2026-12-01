package com.dynokore.platform.configresolver

import com.dynokore.platform.tenancykernel.SqlIdentifier

/** The statement of [ConfigSchema.settingTenantsDdl] (split out of that object). */
internal object ConfigReplaySql {
    /**
     * `<schema>.config_setting_tenants() returns setof uuid`: the distinct `tenant_id` of `config_setting`. Owned by the
     * sys role, which already reads `tenant_id` under `config_setting_sys_select`, so no grant and no policy is added.
     * SECURITY DEFINER with the fixed search path of the other functions; refused (SQLSTATE 42501) unless the bound
     * tenant is the platform tenant; EXECUTE revoked from PUBLIC and granted to the runtime login only.
     */
    fun settingTenants(
        schema: String,
        runtimeRole: String,
        sysRole: String,
    ): String {
        val s = SqlIdentifier.require(schema, "schema")
        val runtime = SqlIdentifier.require(runtimeRole, "runtime role")
        val sys = SqlIdentifier.require(sysRole, "sys role")
        val fn = "$s.${ConfigSchema.SETTING_TENANTS}"
        return """
            create function $fn() returns setof uuid
            language plpgsql stable security definer set search_path = pg_catalog, $s, pg_temp as $$
            declare
                v_tenant uuid := (select $s.bound_tenant());
            begin
                if v_tenant is distinct from '${ConfigSchema.PLATFORM}'::uuid then
                    raise exception 'the tenants holding settings are listed in a platform transaction'
                        using errcode = '42501';
                end if;
                return query select distinct c.tenant_id from $s.${ConfigSchema.SETTING} c;
            end
            $$;
            grant create on schema $s to $sys;
            alter function $fn() owner to $sys;
            revoke all on function $fn() from public;
            grant execute on function $fn() to $runtime;
            revoke create on schema $s from $sys;
            """.trimIndent()
    }
}
