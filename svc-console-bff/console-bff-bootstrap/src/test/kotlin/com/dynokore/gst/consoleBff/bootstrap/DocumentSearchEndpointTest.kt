package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.ConsoleDb
import com.dynokore.gst.consoleBff.adapters.authz.CatalogueReadPermissions
import com.dynokore.gst.consoleBff.adapters.authz.ConsoleReadAuthorisationFilter
import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.exceptions.EntityScope
import com.dynokore.gst.consoleBff.application.exceptions.ExceptionQueue
import com.dynokore.gst.consoleBff.application.exceptions.ListExceptions
import com.dynokore.gst.consoleBff.application.exceptions.QueuedException
import com.dynokore.gst.consoleBff.application.index.DocumentIndexReads
import com.dynokore.gst.consoleBff.application.index.DocumentSearchHit
import com.dynokore.gst.consoleBff.application.index.DocumentSearchPage
import com.dynokore.gst.consoleBff.application.index.SearchDocumentsQuery
import com.dynokore.gst.consoleBff.application.index.SearchDocumentsResult
import com.dynokore.gst.consoleBff.application.override.OverrideException
import com.dynokore.gst.consoleBff.application.override.OwnerReply
import com.dynokore.gst.consoleBff.application.override.PayloadOverrides
import com.dynokore.gst.consoleBff.application.override.Release
import com.dynokore.gst.consoleBff.application.override.SubmissionOverrides
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import com.dynokore.gst.consoleBff.domain.badge.ItemState
import com.dynokore.gst.consoleBff.domain.exceptions.ExceptionSortKey
import com.dynokore.gst.consoleBff.domain.index.DocumentSearchCriteria
import com.dynokore.gst.consoleBff.domain.index.IndexState
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.HandleOutcome
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.support.AopUtils
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.objenesis.ObjenesisStd
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.validation.beanvalidation.MethodValidationPostProcessor
import org.springframework.web.util.UriUtils
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val PATH = "/bff/document-search"
private const val HEADER = "docUuid,entityRef,documentNumber,version,state,acknowledgementId,issueDate"
private const val SHARED_UEN = "201888888A"
private const val STATUS = "submission.view-status"
private const val CONTENT = "doc.view.content"
private const val BY_ACK = "enquiry-lookup.by-acknowledgement"
private const val ALLOWED = "p-allowed"
private const val NO_CONTENT = "p-no-content"
private const val NO_SCOPE_KEY = "p-no-scope-key"
private val TENANT: UUID = UUID.randomUUID()
private val json = JsonMapper.builder().build()

private fun mvcOf(
    search: DocumentSearch,
    filter: ConsoleReadAuthorisationFilter? = null,
): MockMvc {
    val builder = MockMvcBuilders.standaloneSetup(DocumentSearchController(search))
    if (filter != null) builder.addFilters<org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder>(filter)
    return builder.build()
}

private fun perform(
    mvc: MockMvc,
    tenant: UUID,
    principal: String?,
    params: Array<out Pair<String, String>>,
    accept: String?,
): MockHttpServletResponse {
    val request: MockHttpServletRequestBuilder = get(PATH)
    params.forEach { (name, value) -> request.param(name, value) }
    if (accept != null) request.header("Accept", accept)
    if (principal != null) {
        request.requestAttr(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, principal)
        request.requestAttr(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
    }
    return mvc.perform(request).andReturn().response
}

private fun body(response: MockHttpServletResponse): JsonNode = json.readTree(response.contentAsString)

private fun problem(
    response: MockHttpServletResponse,
    status: Int,
    code: String,
) {
    response.status shouldBe status
    response.contentType.orEmpty() shouldContain "application/problem+json"
    body(response).get("code").asString() shouldBe code
    body(response).has("items") shouldBe false
    body(response).has("nextCursor") shouldBe false
}

private fun found(
    vararg hits: DocumentSearchHit,
    next: String? = null,
) = DocumentSearch { SearchDocumentsResult.Found(DocumentSearchPage(hits.toList(), next)) }

private fun fakeHit(
    number: String?,
    entity: String = "E1",
    ack: String? = null,
) = DocumentSearchHit(UUID.randomUUID().toString(), entity, number, 1, IndexState.READY, ack, null)

private fun fake(
    search: DocumentSearch,
    vararg params: Pair<String, String>,
    accept: String? = null,
) = perform(mvcOf(search), TENANT, ALLOWED, params, accept)

/**
 * INV-AC-15837: GET /bff/document-search. The five calls run over the real test database, with rows written by the
 * index writer's handlers, and over the production read filter, permission table, entity scope, wiring and controller
 * with a real [AuthorityReplica] seeded with fixture grants. The answer rules of the controller run over a fake
 * [DocumentSearch].
 */
class DocumentSearchEndpointTest {
    private val clock: Clock = Clock.systemUTC()
    private val tenant: UUID = UUID.randomUUID()

    /** Each fixture role carries one permission key; the code under test sees keys only. */
    private val replica =
        AuthorityReplica(clock, OperationRoleMap { key -> mapOf("fixture-holder-of-$key" to CellAllowance.PERMITTED) })
    private var version = 0L

    private fun grant(
        principal: String,
        entity: String,
        key: String,
    ) = replica.accept(
        AuthorityChanged(
            TenantId(tenant),
            principal,
            ++version,
            AuthorityRecord.RoleGrantRecord(
                "g-$principal-$entity-$key",
                RoleGrantState.ACTIVE,
                RoleGrant("fixture-holder-of-$key", GrantScope.ENTITY, entity, clock.instant().minusSeconds(60)),
            ),
        ),
    )

    /** Entity grants only, no Tenant-scope grant; nobody holds anything on E3. */
    private fun seedGrants() {
        for (entity in listOf("E1", "E2")) {
            for (key in listOf(STATUS, CONTENT, BY_ACK)) grant(ALLOWED, entity, key)
        }
        grant(NO_CONTENT, "E1", STATUS)
        grant(NO_SCOPE_KEY, "E1", CONTENT)
        grant(NO_SCOPE_KEY, "E1", BY_ACK)
        replica.onSnapshotComplete(version)
    }

    private data class Doc(
        val entity: String,
        val number: String,
        val uen: String,
        val date: String,
        val ack: String? = null,
        val uuid: UUID = UUID.randomUUID(),
    )

    private val e1 = Doc("E1", "INV-E1-A", SHARED_UEN, "2026-03-10", "ACK-E1-$tenant")
    private val e1Second = Doc("E1", "INV-E1-B", SHARED_UEN, "2026-03-11")
    private val e2 = Doc("E2", "INV-E2", "202222222B", "2026-03-12", "ACK-E2-$tenant")

    /** E3 shares the UEN of E1 and has the earliest date, so a leaked hit would head the first page. */
    private val e3 = Doc("E3", "INV-E3", SHARED_UEN, "2026-03-05", "ACK-E3-$tenant")

    private fun envelope(
        doc: Doc,
        type: String,
        sequence: Long?,
        data: String,
    ) = Envelope(
        id = EventId(UUID.randomUUID().toString()),
        source = "/gst/test-svc",
        type = type,
        subject = "doc-1",
        time = Instant.parse("2026-11-12T08:15:30Z"),
        tenant = TenantId(tenant),
        entity = EntityRef(doc.entity),
        docUuid = DocUuid(doc.uuid),
        transactionDate = null,
        docSequence = sequence,
        instanceId = "svc-0",
        correlation = CorrelationId("corr-1"),
        causation = CausationId("cause-1"),
        dataJson = data,
    )

    /** The rows are written by the index writer of the context (its handler beans), never by SQL of this test. */
    private fun index(
        context: ApplicationContext,
        vararg docs: Doc,
    ) {
        val tenants = context.getBean(TenantContext::class.java)
        val transactions = context.getBean(TransactionRunner::class.java)

        fun handle(
            bean: String,
            event: Envelope,
        ) = tenants.bind(TenantId(tenant), "svc:console-bff") {
            transactions.inTransaction { context.getBean(bean, EventHandler::class.java).handle(event) }
        } shouldBe HandleOutcome.APPLIED

        for (doc in docs) {
            val created =
                """{"docUuid":"${doc.uuid}","version":1,"entityRef":"${doc.entity}",""" +
                    """"transactionDate":"${doc.date}",""" +
                    """"scopeVerdict":"SUBMITTABLE","routingFacts":{"direction":"SALE"},""" +
                    """"canonicalDocument":{"parties":{"value":{"buyer":{"identifierScheme":"SG_UEN",""" +
                    """"identifierValue":"${doc.uen}","name":"Buyer Pte Ltd"}}},""" +
                    """"documentNumber":{"value":"${doc.number}"},"documentDate":{"value":"${doc.date}"},""" +
                    """"totals":{"value":{"totalIncludingTax":"109.00"}},""" +
                    """"taxSubtotals":{"value":[{"taxCode":"SR"}]}}}"""
            handle(
                "indexCanonicalVersionHandler",
                envelope(doc, ConsoleEvents.CANONICAL_VERSION_CREATED_TYPE, null, created),
            )
            if (doc.ack != null) {
                handle(
                    "indexSubmissionAcknowledgedHandler",
                    envelope(
                        doc,
                        ConsoleEvents.SUBMISSION_ACKNOWLEDGED_TYPE,
                        null,
                        """{"docUuid":"${doc.uuid}","version":1,"acknowledgementId":"${doc.ack}"}""",
                    ),
                )
            }
        }
    }

    /** The endpoint over the database: the production filter in front of the controller the configuration builds. */
    private inner class Endpoint(
        context: ApplicationContext,
        properties: ConsoleDocumentSearchProperties =
            context.getBean(ConsoleDocumentSearchProperties::class.java),
    ) {
        var searches = 0

        private val wired =
            DocumentSearchConfiguration().documentSearch(
                replica,
                context.getBean(DocumentIndexReads::class.java),
                context.getBean(TenantContext::class.java),
                context.getBean(TransactionRunner::class.java),
                clock,
                properties,
            )
        private val mvc =
            mvcOf(
                {
                    searches++
                    wired.search(it)
                },
                ConsoleReadAuthorisationFilter(CatalogueReadPermissions(), replica, clock),
            )

        fun call(
            principal: String?,
            vararg params: Pair<String, String>,
            accept: String? = null,
        ) = perform(mvc, tenant, principal, params, accept)
    }

    private fun online(
        dir: Path,
        block: (ApplicationContext) -> Unit,
    ) {
        seedGrants()
        val runner = ConsoleContext.online(dir)
        Files.writeString(dir.resolve("tenancy/binding-key-current"), ConsoleDb.BINDING_SECRET)
        runner.run { context ->
            context.startupFailure shouldBe null
            index(context, e1, e1Second, e2, e3)
            block(context)
        }
    }

    private fun items(response: MockHttpServletResponse): List<JsonNode> {
        response.status shouldBe 200
        response.contentType shouldBe "application/json"
        return body(response).get("items").toList()
    }

    private fun uuids(response: MockHttpServletResponse) = items(response).map { it.get("docUuid").asString() }

    /** The CSV lines the JSON items must give: the contract members in contract order, an absent one empty. */
    private fun csvOf(items: List<JsonNode>) =
        HEADER + "\r\n" +
            items.joinToString("") { item ->
                HEADER.split(',').joinToString(",") { item.get(it)?.asString().orEmpty() } + "\r\n"
            }

    @Test
    fun `INV-AC-15837 an entity-level caller gets the five answers and never a hit of E3`(
        @TempDir dir: Path,
    ) = online(dir) { context ->
        val endpoint = Endpoint(context)

        // 1: the Acknowledgement ID of the E3 document
        val first = endpoint.call(ALLOWED, "acknowledgementId" to checkNotNull(e3.ack))
        items(first) shouldBe emptyList()
        body(first).has("nextCursor") shouldBe false
        // control: the same criterion finds a document in scope, so the empty page is the scope, not the index
        uuids(endpoint.call(ALLOWED, "acknowledgementId" to checkNotNull(e1.ack))) shouldBe listOf("${e1.uuid}")

        // 2: the counterparty UEN of an E1 document, no entityRef
        val second = endpoint.call(ALLOWED, "counterparty" to SHARED_UEN)
        uuids(second) shouldBe listOf("${e1.uuid}", "${e1Second.uuid}")
        items(second).map { it.get("entityRef").asString() }.toSet() shouldBe setOf("E1")
        body(second).has("nextCursor") shouldBe false
        val hit = items(second).first()
        hit.get("documentNumber").asString() shouldBe "INV-E1-A"
        hit.get("version").asInt() shouldBe 1
        hit.get("state").asString() shouldBe "ACKNOWLEDGED"
        hit.get("acknowledgementId").asString() shouldBe e1.ack
        hit.get("issueDate").asString() shouldBe "2026-03-10"
        items(second).last().has("acknowledgementId") shouldBe false

        // 3: limit 1 and the same criterion
        val third = endpoint.call(ALLOWED, "counterparty" to SHARED_UEN, "limit" to "1")
        uuids(third) shouldBe listOf("${e1.uuid}")
        body(third).get("nextCursor").asString() shouldNotBe ""

        // 4: Accept text/csv holds the same hits as the JSON page
        for ((params, page) in listOf(
            arrayOf("counterparty" to SHARED_UEN) to second,
            arrayOf("counterparty" to SHARED_UEN, "limit" to "1") to third,
        )) {
            val csv = endpoint.call(ALLOWED, *params, accept = "text/csv")
            csv.status shouldBe 200
            csv.contentType shouldBe "text/csv;charset=UTF-8"
            csv.contentAsString shouldBe csvOf(items(page))
        }

        // 5: denied for doc.view.content with a counterparty criterion: the filter admits, the use case refuses
        val before = endpoint.searches
        for (accept in listOf(null, "text/csv")) {
            val denied = endpoint.call(NO_CONTENT, "counterparty" to SHARED_UEN, accept = accept)
            problem(denied, 403, "SRT-004")
            denied.contentAsString shouldNotContain "INV-E1"
        }
        endpoint.searches shouldBe before + 2
    }

    @Test
    fun `INV-AC-15837 a caller with the scope key on no entity is refused by the filter and the use case is not called`(
        @TempDir dir: Path,
    ) = online(dir) { context ->
        val endpoint = Endpoint(context)
        problem(endpoint.call(NO_SCOPE_KEY, "counterparty" to SHARED_UEN), 403, "SRT-004")
        problem(endpoint.call(NO_SCOPE_KEY), 403, "SRT-004")
        endpoint.searches shouldBe 0
        problem(endpoint.call(null, "counterparty" to SHARED_UEN), 401, "SRT-003")
        endpoint.searches shouldBe 0
    }

    @Test
    fun `malformedCursorAnswers400`(
        @TempDir dir: Path,
    ) = online(dir) { context ->
        val endpoint = Endpoint(context)
        val refused = endpoint.call(ALLOWED, "counterparty" to SHARED_UEN, "limit" to "1", "cursor" to "not-a-cursor")
        problem(refused, 400, "SRT-001")
        val sibling = siblingBadCursor()
        refused.status shouldBe sibling.status
        refused.contentType shouldBe sibling.contentType
        withoutCorrelation(refused) shouldBe withoutCorrelation(sibling)
        problem(endpoint.call(ALLOWED, "cursor" to ""), 400, "SRT-001")

        val third = endpoint.call(ALLOWED, "counterparty" to SHARED_UEN, "limit" to "1")
        val next =
            endpoint.call(
                ALLOWED,
                "counterparty" to SHARED_UEN,
                "limit" to "1",
                "cursor" to body(third).get("nextCursor").asString(),
            )
        uuids(next) shouldBe listOf("${e1Second.uuid}")
        body(next).has("nextCursor") shouldBe false
    }

    @Test
    fun `INV-AC-15837 an absent limit is the configured default page size, not the generated one`(
        @TempDir dir: Path,
    ) = online(dir) { context ->
        val endpoint = Endpoint(context, ConsoleDocumentSearchProperties(maxLimit = 2, defaultLimit = 1))
        uuids(endpoint.call(ALLOWED, "counterparty" to SHARED_UEN)) shouldBe listOf("${e1.uuid}")
        uuids(endpoint.call(ALLOWED, "counterparty" to SHARED_UEN, "limit" to "")) shouldBe listOf("${e1.uuid}")
        uuids(endpoint.call(ALLOWED, "counterparty" to SHARED_UEN, "limit" to "2")).size shouldBe 2
        problem(endpoint.call(ALLOWED, "limit" to "3"), 400, "SRT-001")
        problem(endpoint.call(ALLOWED, "limit" to "0"), 400, "SRT-001")
    }

    private fun withoutCorrelation(response: MockHttpServletResponse) =
        body(response).properties().filter { it.key != "correlationId" }.associate { it.key to it.value }

    /** The answer of the sibling exception list read to a cursor it does not accept. */
    private fun siblingBadCursor(): MockHttpServletResponse {
        val scope =
            object : EntityScope {
                override fun entitiesOf(
                    tenantId: String,
                    principalId: String,
                ) = setOf("E1")
            }
        val queue =
            object : ExceptionQueue {
                override fun page(
                    tenantId: String,
                    entityRefs: Set<String>,
                    state: ItemState?,
                    deferred: Boolean,
                    after: ExceptionSortKey?,
                    limit: Int,
                ) = emptyList<QueuedException>()
            }
        val mvc =
            MockMvcBuilders
                .standaloneSetup(
                    ExceptionsController(
                        ListExceptions(scope, queue, 500),
                        unusedOverride(),
                        OverridesProblemMapper(),
                        unusedPreviewOverride(),
                        ObjenesisStd(false).newInstance(ResolveGroup::class.java),
                        ResolveGroupProblemMapper(),
                    ),
                ).setControllerAdvice(ExceptionsProblemAdvice())
                .build()
        return mvc
            .perform(
                get("/v1/exceptions")
                    .param("cursor", "not-a-cursor")
                    .accept(MediaType.ALL)
                    .requestAttr(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, ALLOWED)
                    .requestAttr(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString()),
            ).andReturn()
            .response
    }

    private fun unusedOverride() =
        OverrideException(
            { null },
            { _, _, _ -> false },
            object : PayloadOverrides {
                override fun latestVersion(docUuid: String): OwnerReply<Long> = OwnerReply.Unavailable("unused")

                override fun override(
                    docUuid: String,
                    version: Long,
                    code: String,
                    reason: String,
                ): OwnerReply<Release> = OwnerReply.Unavailable("unused")
            },
            object : SubmissionOverrides {
                override fun latestCheck(
                    entityRef: String,
                    periodRef: String,
                ): OwnerReply<String> = OwnerReply.Unavailable("unused")

                override fun override(
                    entityRef: String,
                    periodRef: String,
                    checkId: String,
                    reason: String,
                ): OwnerReply<Release> = OwnerReply.Unavailable("unused")
            },
        )

    @Test
    fun `illegalArgumentWithoutCursorIsNotMapped`() {
        val failing = DocumentSearch { throw IllegalArgumentException("not about a cursor") }
        val thrown = shouldThrow<Exception> { fake(failing, "counterparty" to "x") }
        thrown.cause.shouldBeInstanceOf<IllegalArgumentException>().message shouldBe "not about a cursor"
        problem(fake(failing, "cursor" to "c"), 400, "SRT-001")
    }

    @Test
    fun `hitWithoutDocumentNumberFailsTheCall`() {
        val good = fakeHit("INV-GOOD")
        val bad = fakeHit(null)
        for (accept in listOf(null, "application/json", "text/csv")) {
            val response = fake(found(good, bad, next = "n"), accept = accept)
            problem(response, 500, "SRT-010")
            response.contentAsString shouldNotContain good.docUuid
            response.contentAsString shouldNotContain bad.docUuid
            response.contentAsString shouldNotContain "INV-GOOD"
        }
    }
}

/** INV-AC-15837: the answer rules of the controller over a fake [DocumentSearch], and its wiring. */
class DocumentSearchAnswersTest {
    @Test
    fun `INV-AC-15837 a CSV cell a spreadsheet would run is prefixed and RFC 4180 quoting applies`() {
        val numbers =
            listOf("=1+1", "+1", "-1", "@a", "a,b", "say \"x\"", "line\nbreak", "cr\rcell", "=a,b", "plain=1")
        val hits = numbers.map { fakeHit(it) }
        val response = fake(found(*hits.toTypedArray(), next = "n"), accept = "text/csv")
        val written =
            listOf(
                "'=1+1",
                "'+1",
                "'-1",
                "'@a",
                "\"a,b\"",
                "\"say \"\"x\"\"\"",
                "\"line\nbreak\"",
                "\"cr\rcell\"",
                "\"'=a,b\"",
                "plain=1",
            )
        response.contentAsString shouldBe
            "$HEADER\r\n" +
            hits.indices.joinToString("") { "${hits[it].docUuid},E1,${written[it]},1,READY,,\r\n" }
        // every column passes through the same cell rule
        val other = fake(found(fakeHit("n", entity = "=E", ack = "@ACK")), accept = "text/csv").contentAsString
        other shouldContain ",'=E,n,1,READY,'@ACK,\r\n"
        // the body is UTF-8
        val nonAscii = "\u767a\u7968-\u00e9"
        fake(found(fakeHit(nonAscii)), accept = "text/csv").getContentAsString(Charsets.UTF_8) shouldContain nonAscii
        fake(found(), accept = "text/csv").contentAsString shouldBe "$HEADER\r\n"
    }

    @Test
    fun `INV-AC-15837 JSON is the default and CSV is chosen only by the Accept header`() {
        val search = found(fakeHit("n"))
        val csv = "text/csv;charset=UTF-8"
        val expected =
            mapOf(
                null to "application/json",
                "*/*" to "application/json",
                "application/json" to "application/json",
                "application/json, text/csv" to "application/json",
                "text/csv;q=0.5, application/json" to "application/json",
                "application/*, text/csv;q=0.9" to "application/json",
                "text/csv" to csv,
                "TEXT/CSV" to csv,
                "text/*" to csv,
                "text/csv, */*;q=0.8" to csv,
                "text/csv, */*" to csv,
                "application/json;q=0.1, text/csv" to csv,
            )
        expected.forEach { (accept, type) ->
            accept to fake(search, accept = accept).contentType shouldBe (accept to type)
        }
        fake(search, "format" to "csv").contentType shouldBe "application/json"
    }

    @Test
    fun `INV-AC-15837 every parameter reaches the use case and the caller is the session's`() {
        val queries = mutableListOf<SearchDocumentsQuery>()
        val recording =
            DocumentSearch {
                queries += it
                SearchDocumentsResult.Found(DocumentSearchPage(emptyList(), null))
            }
        val uuid = UUID.randomUUID()
        fake(
            recording,
            "entityRef" to "E1",
            "documentNumber" to "N-1",
            "docUuid" to "$uuid",
            "acknowledgementId" to "A-1",
            "counterparty" to "Buyer",
            "amountFrom" to "-1.50",
            "amountTo" to "100",
            "dateFrom" to "2026-01-02",
            "dateTo" to "2026-03-04",
            "state" to "NOT_SUBMITTABLE",
            "categoryCode" to "SR",
            "errorCode" to "SUB-001",
            "limit" to "7",
            "cursor" to "c-1",
        ).status shouldBe 200
        fake(recording).status shouldBe 200
        queries shouldBe listOf(query(everyCriterion(uuid)), query(DocumentSearchCriteria()))
    }

    private fun query(criteria: DocumentSearchCriteria) = SearchDocumentsQuery(TENANT.toString(), ALLOWED, criteria)

    private fun everyCriterion(uuid: UUID) =
        DocumentSearchCriteria(
            "E1",
            "N-1",
            "$uuid",
            "A-1",
            "Buyer",
            "-1.50".toBigDecimal(),
            "100".toBigDecimal(),
            LocalDate.parse("2026-01-02"),
            LocalDate.parse("2026-03-04"),
            IndexState.NOT_SUBMITTABLE,
            "SR",
            "SUB-001",
            7,
            "c-1",
        )

    @Test
    fun `INV-AC-15837 an unknown state, a refused page size and a missing session never answer hits`() {
        val never = DocumentSearch { error("not called") }
        for (state in listOf("ready", "READY ", "UNKNOWN", "")) {
            problem(fake(never, "state" to state), 400, "SRT-001")
        }
        problem(fake({ SearchDocumentsResult.BadLimit }), 400, "SRT-001")
        problem(fake({ SearchDocumentsResult.Forbidden }, accept = "text/csv"), 403, "SRT-004")
        problem(perform(mvcOf(never), TENANT, null, emptyArray(), null), 401, "SRT-003")
    }

    @Test
    fun `INV-AC-15837 behind the validation proxy a parameter outside the contract bounds gives 400 and no search`() {
        var searches = 0
        val counting =
            DocumentSearch {
                searches++
                SearchDocumentsResult.Found(DocumentSearchPage(emptyList(), null))
            }
        // the generated interface is @Validated: the application serves the controller through this proxy
        val validation =
            MethodValidationPostProcessor().apply {
                isProxyTargetClass = true // as Spring Boot sets it (spring.aop.proxy-target-class)
                afterPropertiesSet()
            }
        val proxy =
            validation.postProcessAfterInitialization(DocumentSearchController(counting), "documentSearchController")
        AopUtils.isCglibProxy(proxy) shouldBe true
        val proxied = MockMvcBuilders.standaloneSetup(proxy).build()
        val long = "E".repeat(41)
        for (param in listOf("limit" to "501", "amountFrom" to "abc", "entityRef" to long)) {
            problem(perform(proxied, TENANT, ALLOWED, arrayOf(param), null), 400, "SRT-001")
        }
        searches shouldBe 0
        perform(proxied, TENANT, ALLOWED, arrayOf("limit" to "500", "entityRef" to "E1"), null).status shouldBe 200
        searches shouldBe 1
    }

    @Test
    fun `INV-AC-15837 the application context wires the search with the page sizes of application yaml`(
        @TempDir dir: Path,
    ) {
        ConsoleContext.offline(dir).run { context ->
            context.startupFailure shouldBe null
            context.getBeansOfType(DocumentSearchController::class.java).size shouldBe 1
            context.getBeansOfType(DocumentSearch::class.java).size shouldBe 1
            val properties = context.getBean(ConsoleDocumentSearchProperties::class.java)
            properties.maxLimit shouldBe 500
            properties.defaultLimit shouldBe 100
        }
    }

    @Test
    fun `INV-AC-15837 the start fails without either page size key, no default in code`(
        @TempDir dir: Path,
    ) {
        val yaml = checkNotNull(javaClass.getResource("/application.yaml")).readText()
        val block = "  document-search:"

        /** The application over [text] as its only application.yaml. */
        fun start(text: String): Throwable? {
            val file = dir.resolve("application-${UUID.randomUUID()}.yaml")
            Files.writeString(file, text)
            var failure: Throwable? = null
            ApplicationContextRunner()
                .withInitializer(ConfigDataApplicationContextInitializer())
                .withUserConfiguration(ConsoleBffApplication::class.java)
                .withPropertyValues(
                    *ConsoleContext.overrides(dir.resolve("mount"), "spring.config.location=file:$file"),
                ).run { failure = it.startupFailure }
            return failure
        }

        fun without(line: Regex): String {
            val head = yaml.substringBefore(block)
            val tail = yaml.substringAfter(block)
            val cut = tail.replaceFirst(line, "")
            cut shouldNotBe tail
            return head + block + cut
        }

        start(yaml) shouldBe null
        for ((line, name) in listOf(
            Regex("\n    max-limit: 500") to "console.document-search.max-limit is required",
            Regex("\n    default-limit: 100") to "console.document-search.default-limit is required",
        )) {
            generateSequence(checkNotNull(start(without(line)))) { it.cause }.last().message shouldBe name
        }
    }
}

/**
 * INV-AC-29815: the CSV answer names its next page in a Link header, and every formula-leading cell is prefixed. The
 * requests carry their parameters in the query string of the URI, so a Link target is followed as it was written.
 */
class DocumentSearchCsvLinkTest {
    /** Two pages for one set of criteria; [queries] records what the controller asked for. */
    private class TwoPages : DocumentSearch {
        val first = listOf(fakeHit("INV-1"), fakeHit("INV-2"))
        val second = listOf(fakeHit("INV-3"))
        val queries = mutableListOf<SearchDocumentsQuery>()

        override fun search(query: SearchDocumentsQuery): SearchDocumentsResult {
            queries += query
            val page =
                when (query.criteria.cursor) {
                    null -> DocumentSearchPage(first, NEXT)
                    NEXT -> DocumentSearchPage(second, null)
                    else -> error("unknown cursor ${query.criteria.cursor}")
                }
            return SearchDocumentsResult.Found(page)
        }
    }

    private fun read(
        search: DocumentSearch,
        target: String,
        accept: String? = "text/csv",
    ): MockHttpServletResponse {
        val request =
            get(URI.create(PATH + target))
                .requestAttr(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, ALLOWED)
                .requestAttr(ConsoleSessionFilter.TENANT_ATTRIBUTE, TENANT.toString())
        if (accept != null) request.header("Accept", accept)
        val response = mvcOf(search).perform(request).andReturn().response
        response.status shouldBe 200
        return response
    }

    /** The target of the only Link header, which has the one link form and no raw delimiter inside the target. */
    private fun target(response: MockHttpServletResponse): String {
        val links = response.getHeaders("Link")
        links.size shouldBe 1
        val link = checkNotNull(Regex("<(\\?[A-Za-z0-9._~%=&-]*)>; rel=\"next\"").matchEntire(links.single())) { links }
        return link.groupValues[1]
    }

    /** The name and value pairs of a query-only reference, decoded. */
    private fun parameters(target: String): List<Pair<String, String>> =
        target.removePrefix("?").split('&').map { pair ->
            val parts = pair.split('=')
            parts.size shouldBe 2
            decode(parts[0]) to decode(parts[1])
        }

    private fun decode(part: String) = URLDecoder.decode(part, Charsets.UTF_8)

    private fun encode(part: String) = UriUtils.encode(part, Charsets.UTF_8)

    private fun uuidsOfCsv(response: MockHttpServletResponse): List<String> {
        val lines = response.contentAsString.removeSuffix("\r\n").split("\r\n")
        lines.first() shouldBe HEADER
        return lines.drop(1).map { it.substringBefore(',') }
    }

    @Test
    fun `INV-AC-29815 following the Link target of the first CSV page gives the second page with no hit lost`() {
        val search = TwoPages()
        val first = read(search, "?counterparty=Buyer&limit=2&state=READY")
        val next = target(first)
        parameters(next) shouldBe
            listOf("counterparty" to "Buyer", "limit" to "2", "state" to "READY", "cursor" to NEXT)

        val second = read(search, next)
        uuidsOfCsv(first) shouldBe search.first.map { it.docUuid }
        uuidsOfCsv(second) shouldBe search.second.map { it.docUuid }
        val asked = DocumentSearchCriteria(counterparty = "Buyer", limit = 2, state = IndexState.READY)
        search.queries.map { it.criteria } shouldBe listOf(asked, asked.copy(cursor = NEXT))
    }

    @Test
    fun `INV-AC-29815 the last CSV page has no Link header`() {
        val last = read(TwoPages(), "?cursor=${encode(NEXT)}")
        last.contentType shouldBe "text/csv;charset=UTF-8"
        last.getHeaders("Link") shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29815 no JSON answer has a Link header`() {
        val search = TwoPages()
        for (accept in listOf(null, "application/json")) {
            val first = read(search, "?counterparty=Buyer", accept)
            body(first).get("nextCursor").asString() shouldBe NEXT
            first.getHeaders("Link") shouldBe emptyList()
            val second = read(search, "?counterparty=Buyer&cursor=${encode(NEXT)}", accept)
            body(second).has("nextCursor") shouldBe false
            second.getHeaders("Link") shouldBe emptyList()
            (body(first).get("items").toList() + body(second).get("items").toList())
                .map { it.get("docUuid").asString() } shouldBe (search.first + search.second).map { it.docUuid }
        }
    }

    @Test
    fun `INV-AC-29815 a hostile value comes back unchanged from the target and adds no link or header`() {
        val hostile = "x>; rel=\"prev\", &=%\r\nLink: <y+z #\u00e9"
        val name = "u>; ,\"&=\r\n"
        val nextCursor = "n>;, &cursor=%\r\n+"
        val queries = mutableListOf<SearchDocumentsQuery>()
        val search =
            DocumentSearch {
                queries += it
                SearchDocumentsResult.Found(DocumentSearchPage(listOf(fakeHit("n")), nextCursor))
            }
        val given = listOf("counterparty" to hostile, name to "1", "extra" to "a", "extra" to "", "cursor" to "old")
        val query = given.joinToString("&", prefix = "?") { "${encode(it.first)}=${encode(it.second)}" }

        val first = read(search, query)
        val next = target(first)
        parameters(next) shouldBe given.dropLast(1) + ("cursor" to nextCursor)
        // the answer has the headers of the answer to a plain value, so the value added none
        first.headerNames.sorted() shouldBe read(search, "?counterparty=plain").headerNames.sorted()

        queries.clear()
        read(search, query)
        read(search, next)
        queries.map { it.criteria } shouldBe
            listOf("old", nextCursor).map { DocumentSearchCriteria(counterparty = hostile, cursor = it) }
    }

    @Test
    fun `INV-AC-29815 a cell that starts with any of the six formula characters is prefixed with a single quote`() {
        val cells =
            listOf(
                "=c" to "'=c",
                "+c" to "'+c",
                "-c" to "'-c",
                "@c" to "'@c",
                "\tc" to "'\tc",
                // RFC 4180 quoting applies after the prefix
                "\rc" to "\"'\rc\"",
            )
        val hits = cells.map { fakeHit(it.first) }
        read(found(*hits.toTypedArray()), "").contentAsString shouldBe
            "$HEADER\r\n" +
            hits.indices.joinToString("") { "${hits[it].docUuid},E1,${cells[it].second},1,READY,,\r\n" }
    }

    private companion object {
        const val NEXT = "page 2+/="
    }
}
