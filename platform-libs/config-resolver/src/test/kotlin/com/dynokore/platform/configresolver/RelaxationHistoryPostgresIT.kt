package com.dynokore.platform.configresolver

import com.dynokore.platform.configresolver.WriteCatalogue.DUE_DATE
import com.dynokore.platform.configresolver.WriteCatalogue.TENANT_CONTROL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate

/** INV-T-31858 (INV-AC-31857): every acknowledgement in force on any day of a period, on real PostgreSQL 16, 17, 18. */
@Tag("integration")
class RelaxationHistoryPostgresIT : WritePathBase() {
    private val sole = one("TENANT_ADMIN_SOLE")
    private val officer = one("SECURITY_OFFICER")
    private val setter = actor("a2", "tenant.admin")

    private fun day(
        month: Int,
        dayOfMonth: Int,
    ) = LocalDate.of(2026, month, dayOfMonth)

    private fun Run.reader(
        catalogue: VariationPointCatalogue = WriteCatalogue.catalogue,
        schema: String = WriteHarness.SCHEMA,
    ) = JdbcRelaxationHistoryReader(h.dsl, catalogue, DeploymentForm.SAAS, schema)

    private fun Run.during(
        from: LocalDate,
        to: LocalDate,
        scope: PolicyScope = tenantScope,
        key: VariationPointKey = TENANT_CONTROL,
        tenant: Run = this,
        reader: JdbcRelaxationHistoryReader = reader(),
    ) = h.inTenant(tenant.t) { reader.acknowledgementsDuring(key, scope, from, to) }

    /** Acknowledges the looser option from [from] and sets it from [from]; returns the new relaxation. */
    private fun Run.relax(
        from: LocalDate,
        selected: List<SelectedOption> = sole,
        catalogue: VariationPointCatalogue = WriteCatalogue.catalogue,
    ): RelaxationId {
        val w = h.writer(catalogue = catalogue)
        val status =
            ack(ackCmd(TENANT_CONTROL, tenantScope, ScopeLevel.TENANT, selected, admin, "tenant.admin", from = from), w)
        put(
            set(TENANT_CONTROL, tenantScope, ScopeLevel.TENANT, selected, setter, from, relaxation = status.relaxation),
            w,
        )
        return status.relaxation
    }

    private fun Run.tighten(from: LocalDate) =
        put(set(TENANT_CONTROL, tenantScope, ScopeLevel.TENANT, officer, setter, from))

    /** T1's story: relaxed on 2026-10-01, the default option again on 2026-11-01. */
    private fun Run.story(): RelaxationId = relax(today).also { tighten(nextMonth) }

    private fun List<RelaxationHistoryEntry>.relaxations() = map { it.acknowledgement.relaxation }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 a a value in force on the start day is listed`(image: String) {
        val r = Run(image)
        val relaxation = r.story()
        val found = r.during(day(10, 15), day(10, 20))
        assertEquals(listOf(relaxation), found.relaxations())
        assertEquals(TENANT_CONTROL, found.single().key)
        assertEquals(listOf("TENANT_ADMIN_SOLE"), found.single().looserOptionKeys)
        assertEquals("admin", found.single().acknowledgement.principal)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 b a value taking effect on the end day is listed`(image: String) {
        val r = Run(image)
        val relaxation = r.story()
        assertEquals(listOf(relaxation), r.during(day(9, 20), today).relaxations())
        assertEquals(emptyList<RelaxationHistoryEntry>(), r.during(day(9, 20), day(9, 30)))
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 c a value that ended the day before the start day is not listed`(image: String) {
        val r = Run(image)
        r.story()
        assertEquals(emptyList<RelaxationHistoryEntry>(), r.during(nextMonth, day(11, 10)))
        assertEquals(1, r.during(day(10, 31), day(11, 10)).size)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 d a value tightened inside the period is listed with its acknowledgement`(image: String) {
        val r = Run(image)
        val relaxation = r.story()
        val found = r.during(day(10, 15), day(11, 15))
        assertEquals(listOf(relaxation), found.relaxations())
        assertEquals("tenant.admin", found.single().acknowledgement.role)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 e one acknowledgement met on two days is one entry, two acknowledgers keep recorded order`(
        image: String,
    ) {
        val r = Run(image)
        val relaxation = r.relax(today)
        // A relaxation backs one row, so a second stored version only makes the day 10-10 resolve the same row again.
        val profile =
            set(
                TENANT_CONTROL,
                r.tenantScope,
                ScopeLevel.TENANT,
                officer,
                setter,
                day(10, 10),
                source = SettingSource.PROFILE,
                profile = "PRF-1" to "3",
            )
        r.put(profile)
        assertTrue(r.resolve(TENANT_CONTROL, r.tenantScope, day(10, 10)).source is PolicySource.Override)
        assertEquals(listOf(relaxation), r.during(today, day(10, 20)).relaxations())

        val move = one("NEXT_WORKING_DAY")
        val client = PolicyScope.entity(r.t, "E2", clientEntity = "C2")
        val level = ScopeLevel.CLIENT_ENTITY
        val first = r.ack(ackCmd(DUE_DATE, client, level, move, approver, "tax.approver"))
        val signatory = actor("cs", "client.signatory")
        r.ack(ackCmd(DUE_DATE, client, level, move, signatory, "client.signatory", first.relaxation))
        r.put(set(DUE_DATE, client, level, move, relaxation = first.relaxation))
        val found = r.during(today, day(10, 20), client, DUE_DATE)
        assertEquals(listOf("tax.approver", "client.signatory"), found.map { it.acknowledgement.role })
        assertEquals(listOf("NEXT_WORKING_DAY"), found.first().looserOptionKeys)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 f two entries are ordered by the first day each was met`(image: String) {
        val r = Run(image)
        val first = r.relax(today)
        r.tighten(day(10, 10))
        val second = r.relax(day(10, 20))
        val found = r.during(today, day(10, 31))
        assertEquals(listOf(first, second), found.relaxations())
        assertTrue(found[0].acknowledgement.effectiveFrom < found[1].acknowledgement.effectiveFrom)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 g a catalogue-default value gives the empty list`(image: String) {
        val r = Run(image)
        assertEquals(emptyList<RelaxationHistoryEntry>(), r.during(today, day(12, 31)))
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 h a scope without a tenant and an end before the start each throw IllegalArgumentException`(
        image: String,
    ) {
        val r = Run(image)
        assertThrows(IllegalArgumentException::class.java) { r.during(today, today, PolicyScope.installation()) }
        assertThrows(IllegalArgumentException::class.java) { r.during(nextMonth, today) }
        assertEquals(emptyList<RelaxationHistoryEntry>(), r.during(today, today))
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 i another tenant reads none of the first while the first reads its own`(image: String) {
        val t1 = Run(image)
        val t2 = Run(image)
        t1.story()
        assertEquals(1, t1.during(today, nextMonth).size)
        assertEquals(emptyList<RelaxationHistoryEntry>(), t2.during(today, nextMonth))
        assertEquals(emptyList<RelaxationHistoryEntry>(), t2.during(today, nextMonth, t2.tenantScope, tenant = t2))
        // The connection is bound to T1, so RLS shows T1's rows: only the explicit tenant predicates refuse T2's scope.
        assertEquals(emptyList<RelaxationHistoryEntry>(), t1.during(today, nextMonth, t2.tenantScope))
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 j a store that throws on the setting read makes the call throw`(image: String) {
        val r = Run(image)
        r.story()
        val broken = r.reader(schema = "no_such_schema")
        assertThrows(RuntimeException::class.java) { r.during(today, nextMonth, reader = broken) }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-31857 k the looser option keys are exactly the LOOSER selected options`(image: String) {
        val r = Run(image)
        val base = WriteCatalogue.catalogue.require(TENANT_CONTROL)
        val extra = OptionSpec("OBSERVE_ONLY", Strictness.NEUTRAL)
        val mixed = base.copy(multiSelect = true, options = base.options + extra)
        val catalogue =
            VariationPointCatalogue { key -> if (key == TENANT_CONTROL) mixed else WriteCatalogue.catalogue.find(key) }
        r.relax(today, listOf(SelectedOption("TENANT_ADMIN_SOLE"), SelectedOption("OBSERVE_ONLY")), catalogue)
        val found = r.during(today, today, reader = r.reader(catalogue))
        assertEquals(listOf("TENANT_ADMIN_SOLE"), found.single().looserOptionKeys)
    }
}
