package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.adapters.http.IdentityTriplesController
import com.dynokore.gst.masterdata.application.identity.TripleRepository
import com.dynokore.gst.masterdata.application.permission.TenantPermission
import com.dynokore.gst.masterdata.domain.identity.Constitution
import com.dynokore.gst.masterdata.domain.identity.EntityRef
import com.dynokore.gst.masterdata.domain.identity.IdentityTriple
import com.dynokore.gst.masterdata.domain.identity.PersonRef
import com.dynokore.gst.masterdata.domain.identity.TripleVersion
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import jakarta.servlet.Filter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** 2026-06-15 12:00 Singapore, far from midnight; the boundary context and `today` both use it. */
private val FIXED_CLOCK: java.time.Clock =
    java.time.Clock.fixed(java.time.Instant.parse("2026-06-15T04:00:00Z"), java.time.ZoneOffset.UTC)

private const val BUNDLE = "BUNDLE-2026-11-01"
private const val EXPORT = "/internal/v1/masterdata/identity-triple-bundles/$BUNDLE"
private const val DIFF = "/internal/v1/masterdata/identity-triple-diffs"
private const val HOLDER = "IDN-OPERATOR"
private const val NO_KEY = "IDN-NOKEY"

/**
 * INV-AC-26962 (INV-T-26963, INV-REQ-1128) at the HTTP boundary of `exportIdentityTriples` and
 * `diffIdentityTripleBundle`: the real context over real PostgreSQL and the end-user binding filter of
 * service-runtime. The permission port holds exactly `entity-config.manage` for one person, so any other key text is
 * refused.
 */
class IdentityTripleBundleBoundaryTest {
    private val tenant = TenantId(UUID.randomUUID())
    private val otherTenant = TenantId(UUID.randomUUID())

    private val resolver =
        EndUserPrincipalResolver { header ->
            val entities =
                setOf(
                    com.dynokore.platform.outboxandqueue
                        .EntityRef("E-001"),
                )
            when (header) {
                "Bearer T-OP" -> EndUserPrincipal(HOLDER, tenant, entities)
                "Bearer T-NOKEY" -> EndUserPrincipal(NO_KEY, tenant, entities)
                else -> null
            }
        }

    private fun run(block: (Env) -> Unit) {
        BoundaryFixture
            .runner()
            .withAllowBeanDefinitionOverriding(true)
            .withBean("entityConfigPermission", TenantPermission::class.java, {
                TenantPermission { person, key -> person == HOLDER && key == "entity-config.manage" }
            }, { it.isPrimary = true })
            .withBean(EndUserPrincipalResolver::class.java, { resolver })
            .withBean("clock", java.time.Clock::class.java, { FIXED_CLOCK })
            .withPropertyValues("service-runtime.idempotency.schema=masterdata")
            .run { context ->
                context.startupFailure?.let { throw it }
                block(Env(context))
            }
    }

    private class Env(
        private val context: AssertableWebApplicationContext,
    ) {
        private val mapper = JsonMapper()
        private val mvc =
            MockMvcBuilders
                .webAppContextSetup(context.sourceApplicationContext as WebApplicationContext)
                .also { it.addFilters<DefaultMockMvcBuilder>(*filters()) }
                .build()

        private fun filters(): Array<Filter> =
            context
                .getBeansOfType(FilterRegistrationBean::class.java)
                .filterKeys { it == "endUserPrincipalBindingFilter" || it == "entityRefScopeFilter" }
                .values
                .sortedBy { it.order }
                .map { it.filter as Filter }
                .toTypedArray()

        fun seed(
            tenant: TenantId,
            version: TripleVersion,
        ) {
            val triples = context.getBean(TripleRepository::class.java)
            context.getBean(TenantContext::class.java).bind(tenant, HOLDER) {
                context.getBean(TransactionRunner::class.java).inTransaction {
                    triples.save(version, PersonRef("IDN-PROPOSER"), PersonRef("IDN-CONFIRMER"))
                }
            }
        }

        fun seedAll(
            tenant: TenantId,
            versions: List<TripleVersion>,
        ) {
            val triples = context.getBean(TripleRepository::class.java)
            context.getBean(TenantContext::class.java).bind(tenant, HOLDER) {
                context.getBean(TransactionRunner::class.java).inTransaction {
                    versions.forEach { triples.save(it, PersonRef("IDN-PROPOSER"), PersonRef("IDN-CONFIRMER")) }
                }
            }
        }

        fun send(
            request: MockHttpServletRequestBuilder,
            token: String,
        ): Pair<Int, JsonNode> {
            val response =
                mvc.perform(request.header("Authorization", "Bearer $token")).andReturn().response
            return response.status to mapper.readTree(response.contentAsString)
        }

        fun export(token: String = "T-OP") = send(MockMvcRequestBuilders.get(EXPORT), token)

        fun diff(
            part: String,
            token: String = "T-OP",
        ) = send(MockMvcRequestBuilders.post(DIFF).contentType(MediaType.APPLICATION_JSON).content(part), token)

        /** Every column of every row of every tenant, read past row-level security. */
        fun storedRows(): List<String> =
            BoundaryFixture.asSuperuser { connection ->
                connection
                    .createStatement()
                    .executeQuery("SELECT t::text FROM masterdata.identity_triple t ORDER BY 1")
                    .let { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
            }
    }

    private fun version(
        entity: String,
        supplierGstn: String,
        effectiveFrom: LocalDate = LocalDate.parse("2026-04-01"),
    ) = TripleVersion(
        EntityRef(entity),
        Constitution("PTE_LTD"),
        IdentityTriple("0195:$supplierGstn", "0195:$supplierGstn", supplierGstn),
        effectiveFrom,
    )

    private fun entry(
        entity: String,
        supplierGstn: String,
        sender: String = "0195:$supplierGstn",
        effectiveFrom: LocalDate = LocalDate.parse("2026-04-01"),
    ) = """{"entityRef":"$entity","constitution":"PTE_LTD","senderId":"$sender",""" +
        """"supplierId":"0195:$supplierGstn","supplierGstn":"$supplierGstn","effectiveFrom":"$effectiveFrom"}"""

    /** The business date of [FIXED_CLOCK] in Singapore; never read from the real clock (P160/P161). */
    private val today: LocalDate = LocalDate.now(FIXED_CLOCK.withZone(ZoneId.of("Asia/Singapore")))

    private fun many(count: Int) =
        (1..count).map {
            version(
                "E-" + it.toString().padStart(4, '0'),
                "2019" + it.toString().padStart(5, '0') + "A",
            )
        }

    private fun part(vararg entries: String) = """{"bundleId":"$BUNDLE","triples":[${entries.joinToString(",")}]}"""

    @Test
    fun `INV-AC-26962 export and diff answer from the tenant of the call, change nothing and refuse without the key`() =
        run { env ->
            env.seed(tenant, version("E-001", "201912345A"))
            env.seed(tenant, version("E-002", "201912346B"))
            env.seed(otherTenant, version("E-009", "201999999Z"))
            val before = env.storedRows()

            val (exportStatus, exported) = env.export()
            assertThat(exportStatus).isEqualTo(200)
            assertThat(exported)
                .isEqualTo(JsonMapper().readTree(part(entry("E-001", "201912345A"), entry("E-002", "201912346B"))))

            val (diffStatus, diff) =
                env.diff(part(entry("E-001", "201912345A", "0195:CHANGED"), entry("E-002", "201912346B")))
            assertThat(diffStatus).isEqualTo(200)
            assertThat(diff.path("changes").size()).isEqualTo(1)
            assertThat(
                diff
                    .path("changes")
                    .path(0)
                    .path("change")
                    .asString(),
            ).isEqualTo("CHANGED")
            assertThat(env.storedRows()).isEqualTo(before)

            listOf(env.export("T-NOKEY"), env.diff(part(entry("E-001", "201912345A")), "T-NOKEY")).forEach {
                assertThat(it.first).isEqualTo(403)
                assertThat(it.second.path("code").asString()).isEqualTo("SRT-004")
                assertThat(it.second.has("triples") || it.second.has("changes")).isFalse()
            }
            assertThat(env.storedRows()).isEqualTo(before)
        }

    @Test
    fun `INV-AC-26962 a call without entity-config manage is refused 403 SRT-004`() =
        run { env ->
            listOf(env.export("T-NOKEY"), env.diff(part(), "T-NOKEY")).forEach {
                assertThat(it.first).isEqualTo(403)
                assertThat(it.second.path("code").asString()).isEqualTo("SRT-004")
            }
        }

    @Test
    fun `INV-AC-26962 a part with two triples of one entity and constitution answers 400 SRT-001`() =
        run { env ->
            val (status, body) = env.diff(part(entry("E-001", "201912345A"), entry("E-001", "201912346B")))
            assertThat(status).isEqualTo(400)
            assertThat(body.path("code").asString()).isEqualTo("SRT-001")
        }

    @Test
    fun `INV-AC-26962 the checked key is the contract key`() {
        assertThat(IdentityTriplesController.ENTITY_CONFIG_MANAGE).isEqualTo("entity-config.manage")
    }

    @Test
    fun `INV-AC-26962 the export holds exactly the version in force and the diff compares with it`() =
        run { env ->
            env.seed(tenant, version("E-001", "201912345A", today.minusDays(60)))
            env.seed(tenant, version("E-001", "201912346B", today.minusDays(10)))
            env.seed(tenant, version("E-001", "201912347C", today.plusDays(30)))
            env.seed(tenant, version("E-002", "201912348D", today.plusDays(5)))
            env.seed(otherTenant, version("E-009", "201999999Z", today.minusDays(1)))
            val before = env.storedRows()

            val (status, exported) = env.export()
            assertThat(status).isEqualTo(200)
            assertThat(exported)
                .isEqualTo(
                    JsonMapper().readTree(part(entry("E-001", "201912346B", effectiveFrom = today.minusDays(10)))),
                )

            val active = entry("E-001", "201912346B", effectiveFrom = today.minusDays(10))
            val (sameStatus, same) = env.diff(part(active))
            assertThat(sameStatus).isEqualTo(200)
            assertThat(same.path("changes").size()).isEqualTo(0)

            val scheduled = entry("E-001", "201912347C", effectiveFrom = today.minusDays(10))
            val (changedStatus, changed) = env.diff(part(scheduled))
            assertThat(changedStatus).isEqualTo(200)
            assertThat(changed.path("changes").size()).isGreaterThan(0)
            val kinds: List<String> =
                (0 until changed.path("changes").size()).map {
                    changed
                        .path("changes")
                        .path(it)
                        .path("change")
                        .asString()
                }
            assertThat(kinds.toSet()).isEqualTo(setOf("CHANGED"))
            assertThat(env.storedRows()).isEqualTo(before)
        }

    @Test
    fun `INV-AC-26962 1000 active triples plus a later-dated version are exported whole`() =
        run { env ->
            env.seedAll(tenant, many(1000))
            env.seed(tenant, version("E-0001", "201900001B", today.plusDays(30)))
            val (status, body) = env.export()
            assertThat(status).isEqualTo(200)
            assertThat(body.path("triples").size()).isEqualTo(1000)
        }

    @Test
    fun `INV-AC-26962 1001 active triples are refused by the export and the diff with SRT-010`() =
        run { env ->
            env.seedAll(tenant, many(1001))
            val before = env.storedRows()
            listOf(env.export(), env.diff(part(entry("E-0001", "201900001A")))).forEach {
                assertThat(it.first).isEqualTo(500)
                assertThat(it.second.path("code").asString()).isEqualTo("SRT-010")
                assertThat(it.second.has("triples") || it.second.has("changes")).isFalse()
            }
            assertThat(env.storedRows()).isEqualTo(before)
        }
}
