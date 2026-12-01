package com.dynokore.platform.configresolver

import com.dynokore.platform.outboxandqueue.ReplayPage
import com.dynokore.platform.outboxandqueue.ReplayScope
import com.dynokore.platform.outboxandqueue.ReplayStateSource
import com.dynokore.platform.tenancykernel.SqlIdentifier
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext
import org.jooq.DataType
import org.jooq.Field
import org.jooq.Record
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Runs [block] in a transaction bound to the platform tenant. The source binds no tenant itself: the composition root
 * gives it a port over its own transaction runner and tenant context.
 */
interface PlatformRead {
    fun <T> read(block: () -> T): T
}

/**
 * The replay state source of the stored policy settings (INV-REQ-1241 behaviour 7): every stored row of
 * `config_setting` and `config_installation_setting` is one state, superseded versions included, built by the same
 * [PolicyPayloads] code as the live `PolicyChanged`. [tenants] needs the function [ConfigSchema.SETTING_TENANTS]
 * (migrated by [ConfigSchema.settingTenantsDdl]) and catches no database error: without it the listing throws.
 */
class PolicyReplayStateSource(
    private val dsl: DSLContext,
    schema: String,
    private val platform: PlatformRead,
) : ReplayStateSource {
    private val s = SqlIdentifier.require(schema, "schema")
    private val settings: Table<*> = DSL.table(DSL.name(s, ConfigSchema.SETTING))
    private val installation: Table<*> = DSL.table(DSL.name(s, ConfigSchema.INSTALLATION_SETTING))
    private val columns = SelectedOptionsJooq()
    private val payloads = PolicyPayloads(JsonMapper())

    private val id = field("id", SQLDataType.UUID)
    private val tenantId = field("tenant_id", SQLDataType.UUID)
    private val entityId = field("entity_id", SQLDataType.CLOB)
    private val vpKey = field("vp_key", SQLDataType.CLOB)
    private val scopeLevel = field("scope_level", SQLDataType.CLOB)
    private val scopeId = field("scope_id", SQLDataType.CLOB)
    private val source = field("source", SQLDataType.CLOB)
    private val profileId = field("profile_id", SQLDataType.CLOB)
    private val profileVersion = field("profile_version", SQLDataType.CLOB)
    private val effectiveFrom = field("effective_from", SQLDataType.LOCALDATE)
    private val setBy = field("set_by", SQLDataType.CLOB)
    private val reason = field("reason", SQLDataType.CLOB)
    private val recordedAt = field("recorded_at", SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val relaxationRef = field("relaxation_ref", SQLDataType.UUID)
    private val seq = field("seq", SQLDataType.BIGINT)

    override val eventType: String get() = ConfigSchema.POLICY_CHANGED

    override fun tenants(): List<TenantId> =
        platform.read {
            val listed =
                dsl
                    // A set-returning function in the select list gives one row per tenant.
                    .select(DSL.function(DSL.name(s, ConfigSchema.SETTING_TENANTS), SQLDataType.UUID))
                    .fetch { TenantId(checkNotNull(it.value1())) }
            val installed = dsl.fetchExists(installation)
            if (installed) listed + TenantId.PLATFORM else listed
        }

    override fun page(
        scope: ReplayScope?,
        cursor: String?,
        limit: Int,
    ): ReplayPage {
        require(limit >= 1) { "a page holds at least one state" }
        val after = cursor?.let { requireNotNull(it.toLongOrNull()) { "not a cursor of this source" } }
        val bound = dsl.select(DSL.function(DSL.name(s, "bound_tenant"), SQLDataType.UUID)).fetchOne()?.value1()
        // One row more than the page tells whether another page follows.
        val rows =
            if (bound == TenantId.PLATFORM.value) {
                installationRows(scope, after, limit + 1)
            } else {
                tenantRows(scope, after, limit + 1)
            }
        val page = rows.take(limit)
        val next = if (rows.size > limit) page.last().second.toString() else null
        return ReplayPage(page.map { payloads.replayed(it.first) }, next)
    }

    private fun tenantRows(
        scope: ReplayScope?,
        after: Long?,
        limit: Int,
    ): List<Pair<SettingVersion, Long>> {
        var condition = DSL.noCondition()
        if (after != null) condition = condition.and(seq.gt(after))
        if (scope is ReplayScope.Entity) condition = condition.and(entityId.eq(scope.entity.value))
        if (scope is ReplayScope.Period) condition = condition.and(periodOf(scope))
        return dsl
            .select(
                seq,
                id,
                tenantId,
                entityId,
                vpKey,
                scopeLevel,
                scopeId,
                columns.keys,
                columns.values,
                source,
                profileId,
                profileVersion,
                effectiveFrom,
                setBy,
                reason,
                recordedAt,
                relaxationRef,
            ).from(settings)
            .where(condition)
            .orderBy(seq)
            .limit(limit)
            .fetch { row -> tenantVersion(row) to row.get(seq) }
    }

    private fun tenantVersion(row: Record): SettingVersion {
        val target =
            SettingTarget(
                TenantId(checkNotNull(row.get(tenantId))),
                ScopeRef(ScopeLevel.valueOf(row.get(scopeLevel)), row.get(scopeId)),
                row.get(entityId),
            )
        return SettingVersion(
            id = row.get(id),
            key = VariationPointKey(row.get(vpKey)),
            target = target,
            selected = columns.read(row.get(columns.keys), row.get(columns.values)),
            source = SettingSource.valueOf(row.get(source)),
            profileId = row.get(profileId),
            profileVersion = row.get(profileVersion),
            effectiveFrom = row.get(effectiveFrom),
            setBy = row.get(setBy),
            reason = row.get(reason),
            recordedAt = row.get(recordedAt).toInstant(),
            relaxation = row.get(relaxationRef)?.let { RelaxationId(it) },
        )
    }

    private fun installationRows(
        scope: ReplayScope?,
        after: Long?,
        limit: Int,
    ): List<Pair<SettingVersion, Long>> {
        if (scope is ReplayScope.Entity) return emptyList()
        var condition = DSL.noCondition()
        if (after != null) condition = condition.and(seq.gt(after))
        if (scope is ReplayScope.Period) condition = condition.and(periodOf(scope))
        return dsl
            .select(seq, id, vpKey, columns.keys, columns.values, effectiveFrom, setBy, reason, recordedAt)
            .from(installation)
            .where(condition)
            .orderBy(seq)
            .limit(limit)
            .fetch { row ->
                // As JdbcSettingWrites.installationVersions: an installation value is an override, no profile, no relaxation.
                SettingVersion(
                    id = row.get(id),
                    key = VariationPointKey(row.get(vpKey)),
                    target = SettingTarget(null, PolicyScope.INSTALLATION_REF, null),
                    selected = columns.read(row.get(columns.keys), row.get(columns.values)),
                    source = SettingSource.OVERRIDE,
                    profileId = null,
                    profileVersion = null,
                    effectiveFrom = row.get(effectiveFrom),
                    setBy = row.get(setBy),
                    reason = row.get(reason),
                    recordedAt = row.get(recordedAt).toInstant(),
                    relaxation = null,
                ) to row.get(seq)
            }
    }

    private fun periodOf(scope: ReplayScope.Period) =
        recordedAt
            .ge(OffsetDateTime.ofInstant(scope.from, ZoneOffset.UTC))
            .and(recordedAt.lt(OffsetDateTime.ofInstant(scope.to, ZoneOffset.UTC)))

    private fun <T> field(
        name: String,
        type: DataType<T>,
    ): Field<T> = DSL.field(DSL.name(name), type)
}
