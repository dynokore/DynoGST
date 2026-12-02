package com.dynokore.gst.tenancy.adapters.persistence

import com.dynokore.gst.tenancy.adapters.PgTestImages
import com.dynokore.gst.tenancy.adapters.persistence.jooq.tables.references.ENTITY
import com.dynokore.gst.tenancy.adapters.persistence.jooq.tables.references.TENANT
import com.dynokore.gst.tenancy.adapters.persistence.jooq.tables.references.TENANT_GROUP
import com.dynokore.gst.tenancy.application.offboarding.UnavailableInput
import com.dynokore.gst.tenancy.application.rendition.RenditionAttestation
import com.dynokore.gst.tenancy.domain.AttestationState
import com.dynokore.gst.tenancy.domain.Renderer
import com.dynokore.platform.tenancykernel.BindingKeyMigration
import com.dynokore.platform.tenancykernel.BindingSignature
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * INV-AC-27910 over PostgreSQL with forced row-level security: [JooqRenditionStore.missing] reads the CURRENT document
 * classes of an entity from the attestation rows and fails closed on a database failure.
 */
class JooqRenditionCoverageDbTest {
    private val at = Instant.parse("2026-11-09T00:00:00Z")
    private val all = listOf("TYPE_1A", "TYPE_1B", "TYPE_2", "TYPE_3")

    private class Seed(
        val tenant: TenantId,
        val ref: String,
        val other: String,
    )

    private fun context(id: TenantId) =
        object : TenantContext {
            override fun current(): TenantId = id

            override fun currentActor(): String = "actor"

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }

    private fun <T> inTenant(
        seed: Seed,
        block: (JooqRenditionStore) -> T,
    ): T = Db.bound(seed.tenant, "svc:tenancy-svc") { block(JooqRenditionStore(it, context(seed.tenant)) { at }) }

    private fun entity(
        dsl: DSLContext,
        tenant: TenantId,
        group: UUID,
        ref: String,
        tag: String,
    ) {
        dsl
            .insertInto(ENTITY)
            .set(ENTITY.ID, UUID.randomUUID())
            .set(ENTITY.TENANT_ID, tenant.value)
            .set(ENTITY.REF, ref)
            .set(ENTITY.GROUP_ID, group)
            .set(ENTITY.LEGAL_NAME, "Entity")
            .set(ENTITY.CONSTITUTION, "COMPANY")
            .set(ENTITY.CODE, tag.uppercase())
            .set(ENTITY.LIFECYCLE_STATE, "DRAFT")
            .set(ENTITY.STRUCTURE_VERSION, version(dsl))
            .set(ENTITY.CREATED_AT, OffsetDateTime.now(ZoneOffset.UTC))
            .execute()
    }

    private fun seed(): Seed {
        val tag = UUID.randomUUID().toString().take(8)
        val tenant = TenantId(UUID.randomUUID())
        val seed = Seed(tenant, "e-$tag", "o-$tag")
        Db.superuser { dsl ->
            val group = insertTenantAndGroup(dsl, tenant, tag)
            entity(dsl, tenant, group, seed.ref, "E$tag")
            entity(dsl, tenant, group, seed.other, "O$tag")
        }
        return seed
    }

    private fun version(dsl: DSLContext) = dsl.fetchValue("select nextval('tenancy.structure_version_seq')") as Long

    private fun insertTenantAndGroup(
        dsl: DSLContext,
        tenant: TenantId,
        tag: String,
    ): UUID {
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        dsl
            .insertInto(TENANT)
            .set(TENANT.TENANT_ID, tenant.value)
            .set(TENANT.REF, "T-$tag")
            .set(TENANT.LEGAL_NAME, "Legal")
            .set(TENANT.PLAN_REF, "plan")
            .set(TENANT.CONTRACT_REFERENCE, "c-$tag")
            .set(TENANT.STRUCTURE_VERSION, version(dsl))
            .set(TENANT.CREATED_AT, now)
            .execute()
        val group = UUID.randomUUID()
        dsl
            .insertInto(TENANT_GROUP)
            .set(TENANT_GROUP.ID, group)
            .set(TENANT_GROUP.TENANT_ID, tenant.value)
            .set(TENANT_GROUP.REF, "g-$tag")
            .set(TENANT_GROUP.NAME, "Group")
            .set(TENANT_GROUP.KIND, "DIVISIONAL")
            .set(TENANT_GROUP.STRUCTURE_VERSION, version(dsl))
            .set(TENANT_GROUP.CREATED_AT, now)
            .execute()
        return group
    }

    private fun put(
        seed: Seed,
        documentClass: String,
        state: AttestationState = AttestationState.CURRENT,
        ref: String = seed.ref,
    ) = inTenant(seed) { it.put(RenditionAttestation(ref, documentClass, Renderer.SELF, "U1", state)) }

    private fun missing(seed: Seed): List<String> = inTenant(seed) { it.missing(seed.ref) }

    @Test
    fun `INV-AC-27910 an entity with no rows misses all four classes in order`() {
        missing(seed()) shouldBe all
    }

    @Test
    fun `INV-AC-27910 CURRENT rows for all four classes leave none missing`() {
        val s = seed()
        all.forEach { put(s, it) }
        missing(s) shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27910 a REQUESTED_AGAIN row leaves exactly its class missing`() {
        val s = seed()
        all.forEach { put(s, it) }
        put(s, "TYPE_2", AttestationState.REQUESTED_AGAIN)
        missing(s) shouldBe listOf("TYPE_2")
    }

    @Test
    fun `INV-AC-27910 CURRENT rows of another entity of the tenant give nothing for this one`() {
        val s = seed()
        all.forEach { put(s, it, ref = s.other) }
        missing(s) shouldBe all
        inTenant(s) { it.missing(s.other) } shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27910 a stored TAX_INVOICE row leaves all four classes missing`() {
        val s = seed()
        put(s, "TAX_INVOICE")
        missing(s) shouldBe all
    }

    @Test
    fun `a database failure is UnavailableInput and never an empty list`() {
        val s = seed()
        val closed = DriverManager.getConnection(Db.url, "tenancy_runtime", Db.runtimePassword)
        closed.close()
        val store = JooqRenditionStore(DSL.using(closed, SQLDialect.POSTGRES), context(s.tenant)) { at }
        assertThrows(UnavailableInput::class.java) { store.missing(s.ref) }
    }

    private object Db {
        private val RUNTIME_PASSWORD: String = UUID.randomUUID().toString()
        private val KEY: String =
            java.util.HexFormat
                .of()
                .formatHex(ByteArray(32).also(java.security.SecureRandom()::nextBytes))
        private val container: PostgreSQLContainer<*> =
            PostgreSQLContainer(PgTestImages.postgres(PgTestImages.PG17))
                .withStartupTimeout(Duration.ofMinutes(3))
                .withStartupAttempts(3)
                .withCommand(
                    "postgres",
                    "-c",
                    "fsync=off",
                    "-c",
                    "synchronous_commit=off",
                    "-c",
                    "full_page_writes=off",
                ).withLabel("inv.agent", "c-inv-t-27913")

        init {
            container.start()
            Runtime.getRuntime().addShutdownHook(Thread { container.stop() })
            val roles = Files.readString(Path.of("src/integrationTest/resources/roles.sql"))
            DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { c ->
                c.autoCommit = true
                c.createStatement().use { s ->
                    s.execute(roles)
                    s.execute(
                        "CREATE EXTENSION IF NOT EXISTS pgcrypto SCHEMA public;\n" +
                            "CREATE SCHEMA IF NOT EXISTS tenancy AUTHORIZATION tenancy_sys;\n" +
                            "SET ROLE tenancy_sys;\n" +
                            BindingKeyMigration.ddl("tenancy", "tenancy_sys", "tenancy_runtime") +
                            "\nRESET ROLE;",
                    )
                }
            }
            Flyway
                .configure()
                .dataSource(container.jdbcUrl, container.username, container.password)
                .schemas("tenancy")
                .defaultSchema("tenancy")
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate()
            DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { c ->
                c.createStatement().use { s ->
                    s.execute("ALTER ROLE tenancy_runtime LOGIN PASSWORD '$RUNTIME_PASSWORD'")
                    s.execute("GRANT CONNECT ON DATABASE ${container.databaseName} TO tenancy_runtime")
                    s.execute("GRANT USAGE ON SCHEMA tenancy TO tenancy_runtime")
                    s.execute(
                        "INSERT INTO tenancy.binding_key (slot, secret) VALUES ('current', convert_to('$KEY', 'UTF8'))",
                    )
                }
            }
        }

        val url: String get() = container.jdbcUrl
        val runtimePassword: String get() = RUNTIME_PASSWORD

        fun <T> superuser(block: (DSLContext) -> T): T =
            DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use {
                block(DSL.using(it, SQLDialect.POSTGRES))
            }

        /** A runtime-role transaction bound to [tenant] and [actor] as TransactionRunnerImpl does, then committed. */
        fun <T> bound(
            tenant: TenantId,
            actor: String,
            block: (DSLContext) -> T,
        ): T =
            DriverManager.getConnection(container.jdbcUrl, "tenancy_runtime", RUNTIME_PASSWORD).use { c ->
                c.autoCommit = false
                val expiry = BindingSignature.expiryFor(Instant.now(), Duration.ofSeconds(30))
                val signature = BindingSignature.sign(KEY.toByteArray(Charsets.UTF_8), tenant, actor, expiry)
                c
                    .prepareStatement(
                        "select set_config('app.tenant_id', ?, true), set_config('app.actor', ?, true), " +
                            "set_config('app.binding_sig', ?, true)",
                    ).use { s ->
                        s.setString(1, tenant.toString())
                        s.setString(2, actor)
                        s.setString(3, signature)
                        s.execute()
                    }
                val result = block(DSL.using(c, SQLDialect.POSTGRES))
                c.commit()
                result
            }
    }
}
