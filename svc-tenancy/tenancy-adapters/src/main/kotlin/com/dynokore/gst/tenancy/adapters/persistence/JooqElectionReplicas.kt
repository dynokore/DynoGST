package com.dynokore.gst.tenancy.adapters.persistence

import com.dynokore.gst.tenancy.adapters.persistence.jooq.tables.references.ACCESS_POINT_ROUTE
import com.dynokore.gst.tenancy.adapters.persistence.jooq.tables.references.SCOPE_PACK_ACTIVATION
import com.dynokore.gst.tenancy.adapters.persistence.jooq.tables.references.SCOPE_PACK_VERSION
import com.dynokore.gst.tenancy.application.election.AccessPointRouteStore
import com.dynokore.gst.tenancy.application.election.ApprovedSource
import com.dynokore.gst.tenancy.application.election.RouteLookup
import com.dynokore.gst.tenancy.application.election.RouteUpdate
import com.dynokore.gst.tenancy.application.election.ScopePackStore
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** The route replica (jOOQ only, CS-18): one row per Access Point connection; forced RLS hides other tenants' rows. */
class JooqAccessPointRouteStore(
    private val dsl: DSLContext,
    private val tenants: TenantContext,
) : AccessPointRouteStore {
    override fun apply(update: RouteUpdate): Boolean {
        val entityRefs: Array<String?> = update.entityRefs.toTypedArray<String?>()
        val recordedAt = Instant.now().atOffset(ZoneOffset.UTC)
        return dsl
            .insertInto(ACCESS_POINT_ROUTE)
            .set(ACCESS_POINT_ROUTE.TENANT_ID, tenants.current().value)
            .set(ACCESS_POINT_ROUTE.CONNECTION_REF, update.connectionRef)
            .set(ACCESS_POINT_ROUTE.ENTITY_REFS, entityRefs)
            .set(ACCESS_POINT_ROUTE.ROUTE, update.route)
            .set(ACCESS_POINT_ROUTE.VERSION, update.version)
            .set(ACCESS_POINT_ROUTE.RECORDED_AT, recordedAt)
            .onConflict(ACCESS_POINT_ROUTE.TENANT_ID, ACCESS_POINT_ROUTE.CONNECTION_REF)
            .doUpdate()
            .set(ACCESS_POINT_ROUTE.ENTITY_REFS, entityRefs)
            .set(ACCESS_POINT_ROUTE.ROUTE, update.route)
            .set(ACCESS_POINT_ROUTE.VERSION, update.version)
            .set(ACCESS_POINT_ROUTE.RECORDED_AT, recordedAt)
            .where(ACCESS_POINT_ROUTE.VERSION.lt(update.version))
            .execute() > 0
    }

    override fun lookup(entityRef: String): RouteLookup {
        val rows =
            dsl
                .selectFrom(ACCESS_POINT_ROUTE)
                .where(ACCESS_POINT_ROUTE.TENANT_ID.eq(tenants.current().value))
                .and(ACCESS_POINT_ROUTE.ENTITY_REFS.contains(arrayOf<String?>(entityRef)))
                .orderBy(ACCESS_POINT_ROUTE.CONNECTION_REF)
                .fetch()
        val elected = rows.firstOrNull { it.route != null }
        return when {
            rows.isEmpty() -> {
                RouteLookup.NoConnection
            }

            elected != null -> {
                RouteLookup.Elected(elected.connectionRef.column("connection_ref"), elected.route.column("route"))
            }

            else -> {
                RouteLookup.NoRoute(rows.first().connectionRef.column("connection_ref"))
            }
        }
    }
}

/**
 * The scope pack replica (INV-Q-9698): approved exchange-rate sources per staged version and the activations. The
 * tables are of tenancy class REFERENCE (INV-T-30675): every row is a platform row that every tenant reads, and every
 * write is a definer function that answers the platform binding only.
 */
class JooqScopePackStore(
    private val dsl: DSLContext,
    private val mapper: ObjectMapper,
) : ScopePackStore {
    private val platform = TenantId.PLATFORM.value

    override fun stage(
        packIdentifier: String,
        version: String,
        sources: List<ApprovedSource>,
        recordedAt: Instant,
    ): Boolean {
        val json =
            mapper.writeValueAsString(
                sources.map { mapOf("sourceId" to it.sourceId, "bases" to it.bases.sorted()) },
            )
        return PackFunctions.call(
            dsl,
            "store_scope_pack_version",
            DSL.`val`(packIdentifier, SQLDataType.CLOB),
            DSL.`val`(version, SQLDataType.CLOB),
            DSL.`val`(json, SQLDataType.CLOB),
            DSL.`val`(recordedAt.atOffset(ZoneOffset.UTC), SQLDataType.TIMESTAMPWITHTIMEZONE),
        )
    }

    override fun activate(
        packIdentifier: String,
        version: String,
        effectiveFrom: LocalDate,
        recordedAt: Instant,
    ): Boolean {
        val latest =
            dsl
                .select(SCOPE_PACK_ACTIVATION.EFFECTIVE_FROM)
                .from(SCOPE_PACK_ACTIVATION)
                .where(SCOPE_PACK_ACTIVATION.TENANT_ID.eq(platform))
                .and(SCOPE_PACK_ACTIVATION.PACK_IDENTIFIER.eq(packIdentifier))
                .orderBy(SCOPE_PACK_ACTIVATION.EFFECTIVE_FROM.desc())
                .limit(1)
                .fetchOne()
                ?.value1()
        if (latest != null && !effectiveFrom.isAfter(latest)) return false
        return PackFunctions.call(
            dsl,
            "record_scope_pack_activation",
            DSL.`val`(packIdentifier, SQLDataType.CLOB),
            DSL.`val`(version, SQLDataType.CLOB),
            DSL.`val`(effectiveFrom, SQLDataType.LOCALDATE),
            DSL.`val`(recordedAt.atOffset(ZoneOffset.UTC), SQLDataType.TIMESTAMPWITHTIMEZONE),
        )
    }

    override fun approvedOn(on: LocalDate): List<ApprovedSource>? {
        val tenant = platform
        val activations =
            dsl
                .selectFrom(SCOPE_PACK_ACTIVATION)
                .where(SCOPE_PACK_ACTIVATION.TENANT_ID.eq(tenant))
                .and(SCOPE_PACK_ACTIVATION.EFFECTIVE_FROM.le(on))
                .orderBy(SCOPE_PACK_ACTIVATION.EFFECTIVE_FROM.desc())
                .fetch()
        val active = activations.distinctBy { it.packIdentifier }
        val lists =
            active.mapNotNull { activation ->
                dsl
                    .select(SCOPE_PACK_VERSION.EXCHANGE_RATE_SOURCES)
                    .from(SCOPE_PACK_VERSION)
                    .where(SCOPE_PACK_VERSION.TENANT_ID.eq(tenant))
                    .and(SCOPE_PACK_VERSION.PACK_IDENTIFIER.eq(activation.packIdentifier))
                    .and(SCOPE_PACK_VERSION.PACK_VERSION.eq(activation.packVersion))
                    .fetchOne()
                    ?.value1()
            }
        if (lists.isEmpty()) return null
        return lists.flatMap { json ->
            mapper.readTree(json).values().map { node ->
                ApprovedSource(node["sourceId"].asString(), node["bases"].values().map { it.asString() }.toSet())
            }
        }
    }
}

/**
 * The definer functions of the pack replica tables (schema `tenancy`), called by a select (tenancy-jooq refuses a
 * generated routine). Each returns true when it inserted a row, false when the row was already stored.
 */
internal object PackFunctions {
    private const val SCHEMA = "tenancy"

    fun call(
        dsl: DSLContext,
        function: String,
        vararg arguments: Field<*>,
    ): Boolean =
        dsl.select(DSL.function(DSL.name(SCHEMA, function), SQLDataType.BOOLEAN, *arguments)).fetchSingle().value1() ==
            true
}
