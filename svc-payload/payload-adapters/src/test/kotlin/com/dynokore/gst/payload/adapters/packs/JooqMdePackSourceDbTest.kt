package com.dynokore.gst.payload.adapters.packs

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.build.ActivePackRead
import com.dynokore.gst.payload.adapters.build.PintSgPayloadProjector
import com.dynokore.gst.payload.adapters.projection.MdePackOffNetworkPrefix
import com.dynokore.gst.payload.application.build.BuildInput
import com.dynokore.gst.payload.application.build.Projection
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * INV-AC-23580 against the real database. The table is of tenancy class REFERENCE (INV-T-30671): rows are the platform
 * tenant's, seeded and read as the superuser, and the source names the platform tenant.
 */
class JooqMdePackSourceDbTest {
    private val platform = TenantId.PLATFORM.value

    @BeforeEach
    @AfterEach
    fun empty() {
        PayloadDb.superuser().use { c ->
            c.createStatement().use { it.executeUpdate("delete from payload.mde_pack_replica") }
        }
    }

    private fun seed(
        tenant: UUID,
        version: String,
        contents: String,
        active: Boolean,
        identifier: String = "mde-core",
    ) = PayloadDb.superuser().use { c ->
        c
            .prepareStatement(
                "insert into payload.mde_pack_replica(tenant_id, pack_identifier, pack_version, contents, active) " +
                    "values (?, ?, ?, ?::jsonb, ?)",
            ).use {
                it.setObject(1, tenant)
                it.setString(2, identifier)
                it.setString(3, version)
                it.setString(4, contents)
                it.setBoolean(5, active)
                it.executeUpdate()
            }
    }

    private fun read() =
        PayloadDb.superuser().use { c -> JooqMdePackSource(DSL.using(c, SQLDialect.POSTGRES)).active() }

    private fun stored(
        tenant: UUID,
        version: String,
    ): String =
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select contents::text from payload.mde_pack_replica where tenant_id = ? and pack_version = ?",
                ).use {
                    it.setObject(1, tenant)
                    it.setString(2, version)
                    it.executeQuery().use { r ->
                        r.next()
                        r.getString(1)
                    }
                }
        }

    @Test
    fun `INV-AC-23580 active row gives version and contents`() {
        seed(platform, "2.0.0", """{"rows": [1, 2]}""", true)
        val pack = read()!!
        pack.version shouldBe "2.0.0"
        pack.contents shouldBe stored(platform, "2.0.0")
        pack.contents.isEmpty() shouldBe false
    }

    @Test
    fun `INV-AC-23580 no active row gives null`() {
        seed(platform, "1.0.0", """{"a": 1}""", false)
        read() shouldBe null
    }

    @Test
    fun `INV-AC-23580 inactive version is not read`() {
        seed(platform, "1.0.0", """{"old": true}""", false)
        seed(platform, "2.0.0", """{"new": true}""", true)
        val pack = read()!!
        pack.version shouldBe "2.0.0"
        pack.contents shouldBe stored(platform, "2.0.0")
    }

    @Test
    fun `INV-AC-23580 a row of a customer tenant cannot exist and the platform row is read`() {
        seed(platform, "1.0.0", """{"t": 1}""", true)
        val refused = shouldThrow<java.sql.SQLException> { seed(UUID.randomUUID(), "9.0.0", """{"t": 2}""", true) }
        refused.sqlState shouldBe "23514"
        read()!!.version shouldBe "1.0.0"
        read()!!.contents shouldBe stored(platform, "1.0.0")
    }

    @Test
    fun `INV-AC-30261 the projection names the identifier and version of the active row`() {
        // two staged rows share one version under different identifiers; the inactive one is staged first
        seed(platform, "3.0.0", "{}", false, "mde-staged")
        seed(platform, "3.0.0", "{}", true, "mde-active")
        val pack = read()!!
        pack.identifier shouldBe "mde-active"
        val projector =
            PintSgPayloadProjector(
                { "PINT_SG" },
                {
                    ActivePackRead(
                        pack.identifier,
                        pack.version,
                        MdePackOffNetworkPrefix(pack.contents),
                        pack.contents,
                    )
                },
            )
        val built = projector.project(input(), "TYPE_2").shouldBeInstanceOf<Projection.Built>()
        built.packIdentifier shouldBe "mde-active"
        built.packVersion shouldBe "3.0.0"
    }

    private fun input() =
        BuildInput(
            "E-001",
            """
            {"documentTypeCode":{"value":"380","classification":"NONE"},
             "parties":{"value":{
               "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A","name":"Acme"},
               "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A","name":"Buyer"}},"classification":"IDENTIFYING"},
             "documentNumber":{"value":"INV-2026-000123","classification":"NONE"},
             "documentDate":{"value":"2026-03-20","classification":"NONE"},
             "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A","supplierGstn":"M2-1234567-8"},
               "classification":"IDENTIFYING"}}
            """.trimIndent(),
            null,
            "SALE",
            true,
        )
}
