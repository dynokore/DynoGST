package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.SignedBindings
import com.dynokore.gst.payload.adapters.packs.JooqMdePackReplica
import com.dynokore.gst.payload.adapters.projection.MdePackOffNetworkPrefix
import com.dynokore.gst.payload.application.build.BuildInput
import com.dynokore.gst.payload.application.build.BuiltPayloadRecord
import com.dynokore.gst.payload.application.build.PayloadProjector
import com.dynokore.gst.payload.application.build.Projection
import com.dynokore.gst.payload.application.build.RegeneratePayload
import com.dynokore.gst.payload.application.build.Regeneration
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory

/**
 * INV-AC-26170 against the real database as `payload_runtime` with a signed binding: the real replica, the real record
 * adapter and the real projector. A document built while pack "1" is active regenerates byte for byte after pack "2"
 * (another off-network prefix) is activated.
 */
class RecordedRegenerationDbTest {
    private val tenant = UUID.randomUUID()
    private val platform = TenantId.PLATFORM.value

    @BeforeEach
    @AfterEach
    fun emptyPackReplica() {
        PayloadDb.superuser().use { c ->
            c.createStatement().use {
                it.executeUpdate("delete from payload.mde_pack_replica")
                it.executeUpdate("delete from payload.pack_identity")
            }
        }
    }

    private val doc = UUID.randomUUID()
    private val mapper = JsonMapper()

    private fun fixture(name: String) =
        String(checkNotNull(javaClass.getResourceAsStream("/mde/$name")) { name }.use { it.readBytes() })

    private val packOne = fixture("mde-pack-fixture.json")
    private val packTwo = fixture("mde-pack-fixture-prefix-changed.json")
    private val packOther = packTwo.replace("XXUID", "OTHER")

    private val codes = listOf("S", "ZR", "E")

    private val document =
        """
        {"documentTypeCode":{"value":"380"},
         "parties":{"value":{
           "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A"},
           "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A"}}},
         "documentNumber":{"value":"INV-1"},"documentDate":{"value":"2026-03-20"},
         "currency":{"value":"SGD"},
         "lines":{"value":[${
            codes.mapIndexed { i, c ->
                """{"lineNumber":${i + 1},"description":"Item $i","quantity":1,"unitPrice":"1.00","lineAmount":"1.00","taxCode":"$c"}"""
            }.joinToString(",")
        }]},
         "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A","supplierGstn":"M2-1234567-8"}}}
        """.trimIndent()

    private val input = BuildInput("E-001", document, null, "SALE", false)

    private fun <T> runtime(
        bound: UUID = tenant,
        block: (Connection) -> T,
    ): T =
        PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
            c.autoCommit = false
            SignedBindings.bind(c, bound)
            val result = runCatching { block(c) }
            if (result.isSuccess) c.commit() else c.rollback()
            result.getOrThrow()
        }

    private fun replica(c: Connection) = JooqMdePackReplica(DSL.using(c, SQLDialect.POSTGRES))

    private fun records(c: Connection) = JooqBuiltPayloadRecords(DSL.using(c, SQLDialect.POSTGRES)) { tenant }

    private fun sha(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** The projection under the active pack of the replica, as a build does it. */
    private fun activeProjector(replica: JooqMdePackReplica) =
        PintSgPayloadProjector({ "PINT_SG" }, {
            replica.active()?.let {
                ActivePackRead(it.packIdentifier, it.version, MdePackOffNetworkPrefix(it.contentsJson), it.contentsJson)
            }
        })

    private fun build(projector: PayloadProjector) = (projector.project(input, "TYPE_2") as Projection.Built)

    private fun categoryIds(bytes: ByteArray): List<String> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val xml = factory.newDocumentBuilder().parse(bytes.inputStream())
        val cac = "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2"
        val cbc = "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2"
        val lines = xml.documentElement.getElementsByTagNameNS(cac, "InvoiceLine")
        return (0 until lines.length).map { i ->
            val line = lines.item(i) as org.w3c.dom.Element
            val category = line.getElementsByTagNameNS(cac, "ClassifiedTaxCategory").item(0) as org.w3c.dom.Element
            category.getElementsByTagNameNS(cbc, "ID").item(0).textContent
        }
    }

    private fun stageAll(c: Connection) {
        val r = replica(c)
        r.recordIdentity("mde-core", "MDE")
        r.stage("mde-core", "1", packOne)
        r.stage("mde-core", "2", packTwo)
        // a second identifier of the same version with other contents: a selection by version only would read it
        r.recordIdentity("mde-other", "MDE")
        r.stage("mde-other", "1", packOther)
        r.stage("mde-other", "2", packOther)
    }

    private fun original(mdeVersion: String = "1"): Projection.Built =
        run {
            // the packs are the platform tenant's (INV-T-30671): staged and activated under its binding only
            runtime(platform) { c ->
                stageAll(c)
                replica(c).activate("mde-core", "1")
            }
            val built =
                runtime { c ->
                    val built = build(activeProjector(replica(c)))
                    records(c).record(
                        BuiltPayloadRecord(doc, 1, "PINT_SG", "REL-1", "mde-core", mdeVersion, null, sha(built.bytes)),
                    )
                    built
                }
            runtime(platform) { c -> replica(c).activate("mde-core", "2") }
            built
        }

    private fun regenerate(): Regeneration =
        runtime { c ->
            RegeneratePayload(
                inputs = { _, _ -> input },
                types = { _, _ -> "TYPE_2" },
                records = records(c),
                projectors = RecordedPackProjectorSource(replica(c)),
            ).run(doc, 1)
        }

    @Test
    fun `INV-AC-26170 regeneration under a newer active pack equals the original byte for byte`() {
        val built = original()
        val control = runtime { c -> build(activeProjector(replica(c))) }
        control.bytes.contentEquals(built.bytes) shouldBe false

        val result = regenerate().shouldBeInstanceOf<Regeneration.Regenerated>()
        result.bytes.contentEquals(built.bytes) shouldBe true
        result.identicalToBuilt shouldBe true
        val originalCodes = categoryIds(built.bytes)
        originalCodes.shouldNotBeEmpty()
        originalCodes.size shouldBe 3
        categoryIds(result.bytes) shouldContainExactly originalCodes
        originalCodes shouldContainExactly codes
        val stored = ArrayList<String>()
        for (line in mapper.readTree(document).path("lines").path("value")) stored += line.path("taxCode").stringValue()
        stored shouldContainExactly originalCodes
        control.packVersion shouldNotBe built.packVersion
    }

    @Test
    fun `INV-AC-26170 a record naming a version that is not staged is not available while another pack is active`() {
        original(mdeVersion = "9")
        regenerate() shouldBe Regeneration.NotAvailable
    }
}
