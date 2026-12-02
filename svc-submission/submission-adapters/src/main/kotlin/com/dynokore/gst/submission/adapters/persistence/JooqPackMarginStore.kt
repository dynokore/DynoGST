package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.CalendarPackActivation
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.CalendarPackVersion
import com.dynokore.gst.submission.application.pack.CalendarActivation
import com.dynokore.gst.submission.application.pack.CalendarActivationReader
import com.dynokore.gst.submission.application.pack.PackMargin
import com.dynokore.gst.submission.application.pack.PackMarginStore
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.LocalDate

/**
 * [PackMarginStore] and [CalendarActivationReader] over `submission.calendar_pack_version` and
 * `submission.calendar_pack_activation`, tenancy class REFERENCE (INV-ADR-3968 item 4a): the packs are platform rows.
 * Both writes are definer functions that insert with `on conflict do nothing` (the first row of an identifier and
 * version wins) and answer the platform binding only; they return whether a row was inserted. Every read names the
 * platform tenant, whatever tenant the caller passes; the runtime role holds select only.
 */
class JooqPackMarginStore(
    private val dsl: DSLContext,
    private val runner: TransactionRunner,
) : PackMarginStore,
    CalendarActivationReader {
    private val v = CalendarPackVersion.CALENDAR_PACK_VERSION
    private val a = CalendarPackActivation.CALENDAR_PACK_ACTIVATION
    private val platform = TenantId.PLATFORM.value

    override fun stageCalendar(
        tenant: TenantId,
        packIdentifier: String,
        version: String,
        margin: PackMargin?,
    ): Boolean =
        runner.inTransaction {
            call(
                "store_calendar_pack_version",
                DSL.`val`(packIdentifier, SQLDataType.CLOB),
                DSL.`val`(version, SQLDataType.CLOB),
                DSL.`val`(margin?.value, SQLDataType.INTEGER),
                DSL.`val`(margin?.unit?.name, SQLDataType.CLOB),
            )
        }

    override fun recordActivation(
        tenant: TenantId,
        packIdentifier: String,
        version: String,
        effectiveFrom: LocalDate,
    ): Boolean =
        runner.inTransaction {
            call(
                "record_calendar_pack_activation",
                DSL.`val`(packIdentifier, SQLDataType.CLOB),
                DSL.`val`(version, SQLDataType.CLOB),
                DSL.`val`(effectiveFrom, SQLDataType.LOCALDATE),
            )
        }

    /** One definer function of schema `submission`, called by a select (tenancy-jooq refuses a generated routine). */
    private fun call(
        function: String,
        vararg arguments: Field<*>,
    ): Boolean =
        dsl
            .select(DSL.function(DSL.name(SCHEMA, function), SQLDataType.BOOLEAN, *arguments))
            .fetchSingle()
            .value1() == true

    override fun calendarActivations(
        tenant: TenantId,
        onOrBefore: LocalDate,
    ): List<CalendarActivation> =
        runner.inTransaction {
            dsl
                .select(a.PACK_IDENTIFIER, a.PACK_VERSION, a.EFFECTIVE_FROM, v.MARGIN_VALUE, v.MARGIN_UNIT)
                .from(a)
                .join(v)
                .on(
                    v.TENANT_ID
                        .eq(a.TENANT_ID)
                        .and(v.PACK_IDENTIFIER.eq(a.PACK_IDENTIFIER))
                        .and(v.PACK_VERSION.eq(a.PACK_VERSION)),
                ).where(a.TENANT_ID.eq(platform))
                .and(a.EFFECTIVE_FROM.le(onOrBefore))
                .fetch()
                .map { r ->
                    CalendarActivation(
                        checkNotNull(r.get(a.PACK_IDENTIFIER)),
                        checkNotNull(r.get(a.PACK_VERSION)),
                        checkNotNull(r.get(a.EFFECTIVE_FROM)),
                        PackMargin.of(r.get(v.MARGIN_VALUE)?.toLong(), r.get(v.MARGIN_UNIT)),
                    )
                }
        }

    private companion object {
        const val SCHEMA = "submission"
    }
}
