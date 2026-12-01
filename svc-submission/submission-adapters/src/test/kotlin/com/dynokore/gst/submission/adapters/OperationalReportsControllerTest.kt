package com.dynokore.gst.submission.adapters

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.submission.adapters.catalogue.GstErrorCodeOwners
import com.dynokore.gst.submission.adapters.http.ComplianceRefusal
import com.dynokore.gst.submission.adapters.http.ComplianceRefusalAdvice
import com.dynokore.gst.submission.adapters.http.OperationalReportsController
import com.dynokore.gst.submission.adapters.persistence.ExceptionAgeingBands
import com.dynokore.gst.submission.adapters.persistence.JooqExceptionAgeing
import com.dynokore.gst.submission.adapters.persistence.JooqPackActivationHistory
import com.dynokore.gst.submission.adapters.persistence.JooqPackActivations
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingQuery
import com.dynokore.gst.submission.application.compliance.PackActivation
import com.dynokore.gst.submission.application.compliance.PackActivationHistoryQuery
import com.dynokore.gst.submission.contract.model.ExceptionAgeingPage
import com.dynokore.gst.submission.contract.model.PackActivationHistoryPage
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/** The pack activation history delegate over the real use case and table, as `submission_runtime` (INV-REQ-980). */
class OperationalReportsControllerTest {
    private val clock = Clock.fixed(Instant.parse("2026-10-30T00:00:00Z"), ZoneOffset.UTC)
    private val connection =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).also { it.autoCommit = false }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val tenantA = TenantId(UUID.randomUUID())
    private val tenantB = TenantId(UUID.randomUUID())

    /** The tenant the next transaction is bound to, as the request filter binds it in the service. */
    private var bound = tenantA
    private var transactions = 0

    private val runner =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T {
                transactions++
                return asTenant(bound, block)
            }
        }

    @AfterEach
    fun close() = connection.close()

    private fun <T> asTenant(
        tenant: TenantId,
        block: () -> T,
    ): T {
        SignedBindings.bind(connection, tenant.value)
        return try {
            block().also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        }
    }

    private val roleMap =
        OperationRoleMap { key ->
            OperationRoles.rolesFor(DeploymentForm.SAAS, key).mapValues { CellAllowance.valueOf(it.value.name) }
        }

    private val entities = setOf("e01", "e02")

    /** A role the catalogue lists for [key]. */
    private fun holderOf(key: String): String =
        roleMap
            .rolesFor(key)
            .keys
            .sorted()
            .first()

    /** A role the catalogue lists for another read and not for the history read. */
    private fun otherRole(): String =
        (roleMap.rolesFor(OTHER_KEY).keys - roleMap.rolesFor(HISTORY_KEY).keys).sorted().first()

    /** A replica with one tenant grant of [role]; null grants nothing. */
    private fun replica(
        role: String?,
        complete: Boolean = true,
    ) = AuthorityReplica(clock, roleMap).also { replica ->
        if (complete) replica.onSnapshotComplete(0)
        if (role != null) {
            val grant = RoleGrant(role, GrantScope.TENANT, tenantA.toString(), clock.instant().minusSeconds(60))
            val record = AuthorityRecord.RoleGrantRecord("$role-1", RoleGrantState.ACTIVE, grant)
            replica.accept(AuthorityChanged(tenantA, USER, 1L, record))
        }
    }

    private fun reports(replica: AuthorityReplica) =
        OperationalReportsController(
            PackActivationHistoryQuery(replica, JooqPackActivationHistory(dsl, runner)),
            ExceptionAgeingQuery(
                replica,
                JooqExceptionAgeing(dsl, runner, clock, ExceptionAgeingBands(7, 30)),
                GstErrorCodeOwners(),
            ),
        )

    private fun user(covered: Set<String> = entities) =
        EndUserPrincipal(USER, tenantA, covered.map { EntityRef(it) }.toSet(), true)

    private fun <T> inCall(block: () -> T): T =
        CurrentDeadline.callWith(Deadline.after(Duration.ofSeconds(30), clock)) { block() }

    /** Who calls the delegate: by default a covered holder of the read's own key. */
    private inner class Access(
        val controller: OperationalReportsController,
        val caller: EndUserPrincipal = user(),
    )

    private fun history(
        entityRef: String = "e01",
        limit: Int = 100,
        cursor: String? = null,
        by: Access = Access(reports(replica(holderOf(HISTORY_KEY)))),
    ): PackActivationHistoryPage = inCall { by.controller.packActivationHistory(by.caller, entityRef, limit, cursor) }

    private fun refusal(block: () -> Unit): Pair<Int, String> {
        val thrown = runCatching(block).exceptionOrNull()
        val refused = thrown as? ComplianceRefusal ?: throw AssertionError("expected ComplianceRefusal, got $thrown")
        return ComplianceRefusalAdvice().refuse(refused).statusCode.value() to refused.code.code
    }

    private fun daysAgo(days: Long): Instant = clock.instant().minus(Duration.ofDays(days))

    private fun activate(
        eventId: String,
        daysAgo: Long,
        entity: String = "e01",
        tenant: TenantId = tenantA,
        effectiveTo: LocalDate? = null,
    ) = asTenant(tenant) {
        val activation =
            PackActivation(
                eventId,
                entity,
                "pack-$eventId",
                "label-$eventId",
                LocalDate.of(2026, 4, 1),
                effectiveTo,
                "user-$eventId",
                daysAgo(daysAgo),
            )
        JooqPackActivations(dsl).record(tenant, activation) shouldBe true
    }

    /** Four activations of e01, three at one instant, beside rows of another entity and of another tenant. */
    private fun seed() {
        activate("c", 1, effectiveTo = LocalDate.of(2026, 9, 30))
        activate("b", 9)
        activate("B", 9)
        activate("a", 9)
        activate("other-entity", 5, entity = "e02")
        activate("other-tenant", 5, tenant = tenantB)
    }

    /** The pack ids of every page of [limit] rows, following the cursor to the last page. */
    private fun pagesOf(limit: Int): List<List<String>> {
        val pages = mutableListOf<List<String>>()
        var cursor: String? = null
        do {
            val page = history(limit = limit, cursor = cursor)
            pages.add(page.items.map { it.packId })
            cursor = page.nextCursor
        } while (cursor != null && pages.size < MAX_PAGES)
        cursor shouldBe null
        return pages
    }

    @Test
    fun `INV-AC-29778 pages list the entity's activations in (activated_at, event_id) order, each once`() {
        seed()
        // equal times are ordered byte-wise by event id, so the upper-case id comes first
        pagesOf(1) shouldContainExactly
            listOf(listOf("pack-B"), listOf("pack-a"), listOf("pack-b"), listOf("pack-c"))
        pagesOf(3) shouldContainExactly listOf(listOf("pack-B", "pack-a", "pack-b"), listOf("pack-c"))
        pagesOf(4) shouldContainExactly listOf(listOf("pack-B", "pack-a", "pack-b", "pack-c"))
    }

    @Test
    fun `INV-AC-29778 a page carries the stored fields and a cursor, and no total count`() {
        seed()
        val page = history()
        page.nextCursor shouldBe null
        val last = page.items.last()
        listOf(last.packVersion, last.activatedBy) shouldContainExactly listOf("label-c", "user-c")
        last.activatedAt.toInstant() shouldBe daysAgo(1)
        last.effectiveFrom shouldBe LocalDate.of(2026, 4, 1)
        last.effectiveTo shouldBe LocalDate.of(2026, 9, 30)
        page.items.first().effectiveTo shouldBe null
        PackActivationHistoryPage::class.java.declaredFields
            .filterNot { it.isSynthetic }
            .map { it.name }
            .shouldContainExactlyInAnyOrder("items", "nextCursor")
    }

    @Test
    fun `INV-AC-29778 the cursor is a keyset position, so a row stored before it shifts no later page`() {
        seed()
        val first = history(limit = 2)
        activate("earlier", 20)
        history(limit = 2, cursor = first.nextCursor).items.map { it.packId } shouldContainExactly
            listOf("pack-b", "pack-c")
    }

    @Test
    fun `INV-AC-29778 another tenant's rows stay hidden under the tenant clause and under row level security`() {
        activate("mine", 3)
        activate("theirs", 2, tenant = tenantB)
        history().items.map { it.packId } shouldContainExactly listOf("pack-mine")
        // the transaction is bound to another tenant than the one asked for: neither guard alone may serve a row
        bound = tenantB
        history().items shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29778 the tenant clause alone keeps the tenants apart for a role that bypasses row level security`() {
        activate("mine", 3)
        activate("theirs", 2, tenant = tenantB)
        SubmissionDb.superuser().use { bypassing ->
            val direct =
                object : TransactionRunner {
                    override fun <T> inTransaction(block: () -> T): T = block()
                }
            val source = JooqPackActivationHistory(DSL.using(bypassing, SQLDialect.POSTGRES), direct)
            source.page(tenantA, "e01", null, 10).activations.map { it.eventId } shouldContainExactly listOf("mine")
        }
    }

    @Test
    fun `INV-AC-29778 a caller without the permission key is refused SRT-004 and nothing is read`() {
        seed()
        listOf(
            replica(null),
            replica(otherRole()),
            // a replica without a complete snapshot decides nothing, even for a holder
            replica(holderOf(HISTORY_KEY), complete = false),
        ).forEach { replica ->
            val by = Access(reports(replica))
            transactions = 0
            refusal { history(by = by) } shouldBe FORBIDDEN
            refusal { history(cursor = "not-a-cursor", by = by) } shouldBe FORBIDDEN
            transactions shouldBe 0
        }
    }

    @Test
    fun `INV-AC-29778 an entityRef outside the caller's current entity set is SRT-005 and nothing is read`() {
        seed()
        val narrow = Access(reports(replica(holderOf(HISTORY_KEY))), user(covered = setOf("e01")))
        transactions = 0
        refusal { history(entityRef = "e02", by = narrow) } shouldBe NOT_FOUND
        refusal { history(entityRef = "e011", by = narrow) } shouldBe NOT_FOUND
        refusal { history(entityRef = "E01", by = narrow) } shouldBe NOT_FOUND
        transactions shouldBe 0
    }

    @Test
    fun `INV-AC-29778 a cursor made for another entity is refused SRT-001`() {
        seed()
        val cursor = history(limit = 1).nextCursor
        transactions = 0
        refusal { history(entityRef = "e02", cursor = cursor) } shouldBe BAD_REQUEST
        transactions shouldBe 0
    }

    @Test
    fun `INV-AC-29778 a cursor that does not decode is refused SRT-001`() {
        seed()
        listOf(
            "not-a-cursor",
            "***",
            "",
            encoded("other-read", "e01", AT, "a"),
            encoded("pack-activations", "e0", AT, "a"),
            encoded("pack-activations", "e01", AT),
            encoded("pack-activations", "e01", AT, "a", "b"),
            encoded("pack-activations", "e01", "not-a-time", "a"),
            encoded("pack-activations", "e01", "+999999999-01-01T00:00:00Z", "a"),
            encoded("pack-activations", "e01", AT, ""),
        ).forEach { cursor -> refusal { history(cursor = cursor) } shouldBe BAD_REQUEST }
        // the same encoding with every part right is read, so each refusal above is its own fault's
        history(cursor = encoded("pack-activations", "e01", AT, "a")).items.map { it.packId } shouldContainExactly
            listOf("pack-b", "pack-c")
    }

    @Test
    fun `INV-AC-29778 a blank or over-long entityRef and a limit outside 1 to 500 are refused SRT-001`() {
        seed()
        val longest = "e".repeat(40)
        val covering = Access(reports(replica(holderOf(HISTORY_KEY))), user(covered = entities + longest))
        transactions = 0
        listOf<() -> Unit>(
            { history(entityRef = "") },
            { history(entityRef = " ") },
            { history(entityRef = "e".repeat(41)) },
            { history(limit = 0) },
            { history(limit = -1) },
            { history(limit = 501) },
        ).forEach { call -> refusal(call) shouldBe BAD_REQUEST }
        transactions shouldBe 0
        history(entityRef = longest, by = covering).items shouldBe emptyList()
        history(limit = 1).items.size shouldBe 1
        history(limit = 500).items.size shouldBe 4
    }

    private fun ageing(
        entityRef: String? = null,
        periodRef: String? = null,
        limit: Int = 100,
        cursor: String? = null,
        by: Access = Access(reports(replica(holderOf(AGEING_KEY)))),
    ): ExceptionAgeingPage = inCall { by.controller.exceptionAgeing(by.caller, entityRef, periodRef, limit, cursor) }

    private fun raise(
        doc: String,
        code: String,
        entity: String = "e01",
        tenant: TenantId = tenantA,
    ) = asTenant(tenant) {
        dsl.execute(
            "insert into submission.raised_code (tenant_id, doc_uuid, version, entity_ref, period_ref, code, " +
                "raised_at) values (?, ?, 1, ?, '2026-Q1', ?, ?::timestamptz)",
            tenant.value,
            "$doc-${tenant.value}",
            entity,
            code,
            daysAgo(2).atOffset(ZoneOffset.UTC),
        )
    }

    @Test
    fun `INV-AC-29878 the delegate serves the open groups with the catalogue owner or Unassigned and the three bands`() {
        raise("d1", "SUB-099")
        raise("d2", "SUB-099")
        raise("d3", "SUB-099", tenant = tenantB)
        val page = ageing()
        page.nextCursor shouldBe null
        val entry = page.items.single()
        listOf(entry.code, entry.owner, entry.entityRef, entry.periodRef, entry.openCount.toString()) shouldContainExactly
            listOf("SUB-099", "Unassigned", "e01", "2026-Q1", "2")
        entry.oldestRaisedAt.toInstant() shouldBe daysAgo(2)
        entry.ageBuckets.map { it.label to it.count } shouldContainExactly
            listOf("0-7d" to 2, "8-30d" to 0, "31d+" to 0)
        GstErrorCodeOwners().ownerOf("NO-SUCH-CODE") shouldBe "Unassigned"
    }

    @Test
    fun `INV-AC-29878 the delegate refuses 403 without the permission and 404 outside the entity scope and 400 for a bad request`() {
        raise("d1", "SUB-099")
        refusal { ageing(by = Access(reports(replica(null)))) } shouldBe FORBIDDEN
        val narrow = Access(reports(replica(holderOf(AGEING_KEY))), user(covered = setOf("e02")))
        refusal { ageing(entityRef = "e01", by = narrow) } shouldBe NOT_FOUND
        listOf<() -> Unit>(
            { ageing(entityRef = "") },
            { ageing(entityRef = "e".repeat(41)) },
            { ageing(periodRef = " ") },
            { ageing(periodRef = "p".repeat(21)) },
            { ageing(limit = 0) },
            { ageing(limit = 501) },
            { ageing(cursor = "not-a-cursor") },
        ).forEach { call -> refusal(call) shouldBe BAD_REQUEST }
    }

    private fun encoded(vararg parts: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(parts.joinToString("\u0000").toByteArray())

    private companion object {
        const val USER = "holder"
        const val MAX_PAGES = 10

        /** The instant of the three activations of nine days ago. */
        const val AT = "2026-10-21T00:00:00Z"

        // the catalogue key of the read, written here to pin what the use case asks the replica
        const val HISTORY_KEY = "pack-activation-history.view"
        const val AGEING_KEY = "exception-ageing.view"
        const val OTHER_KEY = "submission.view-status"
        val BAD_REQUEST = 400 to "SRT-001"
        val FORBIDDEN = 403 to "SRT-004"
        val NOT_FOUND = 404 to "SRT-005"
    }
}
