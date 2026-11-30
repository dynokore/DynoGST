package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.SignedBindings
import com.dynokore.gst.payload.application.build.BuiltPayloadRecord
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

/** INV-AC-30261 against the real database as `payload_runtime` with a signed binding. */
class JooqBuiltPayloadRecordsDbTest {
    private val t1 = UUID.randomUUID()
    private val t2 = UUID.randomUUID()
    private val doc = UUID.randomUUID()
    private val sha = "0123456789abcdef".repeat(4)

    private fun record(
        version: Int = 3,
        schematron: String? = "SCH-7",
    ) = BuiltPayloadRecord(doc, version, "PINT_SG", "REL-2", "mde-core", "MDE-4", schematron, sha)

    /** One committed transaction of the runtime role bound to [tenant]; a failure rolls it back. */
    private fun <T> runtime(
        tenant: UUID,
        block: (Connection) -> T,
    ): T =
        PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
            c.autoCommit = false
            SignedBindings.bind(c, tenant)
            val result = runCatching { block(c) }
            if (result.isSuccess) c.commit() else c.rollback()
            result.getOrThrow()
        }

    private fun records(
        c: Connection,
        tenant: UUID,
    ) = JooqBuiltPayloadRecords(DSL.using(c, SQLDialect.POSTGRES)) { tenant }

    private fun write(
        record: BuiltPayloadRecord,
        tenant: UUID = t1,
    ) = runtime(tenant) { records(it, tenant).record(record) }

    private fun read(
        version: Int = 3,
        tenant: UUID = t1,
    ) = runtime(tenant) { records(it, tenant).read(doc, version) }

    private fun refusal(sql: String): String? =
        shouldThrow<SQLException> { runtime(t1) { c -> c.createStatement().use { it.execute(sql) } } }.sqlState

    @Test
    fun `INV-AC-30261 every written value is read back with a Schematron version`() {
        write(record())
        read() shouldBe record()
    }

    @Test
    fun `INV-AC-30261 every written value is read back without a Schematron version`() {
        write(record(schematron = null))
        read() shouldBe record(schematron = null)
    }

    @Test
    fun `INV-AC-30261 each version has its own record and a version without one reads null`() {
        write(record(version = 1, schematron = null))
        write(record(version = 2))
        read(1) shouldBe record(version = 1, schematron = null)
        read(2) shouldBe record(version = 2)
        read(3) shouldBe null
    }

    @Test
    fun `INV-AC-30261 a second record of the same key fails and the first is kept`() {
        write(record())
        val second = record().copy(specificationRelease = "REL-9", schematronPackVersion = null)
        shouldThrow<DataAccessException> { write(second) }.sqlState() shouldBe "23505"
        shouldThrow<DataAccessException> { write(record()) }.sqlState() shouldBe "23505"
        read() shouldBe record()
    }

    @Test
    fun `INV-AC-30261 the runtime role can neither update nor delete a record`() {
        write(record())
        refusal("update payload.built_payload_record set specification_release = 'REL-9'") shouldBe "42501"
        refusal("delete from payload.built_payload_record") shouldBe "42501"
        read() shouldBe record()
    }

    @Test
    fun `INV-AC-30261 another tenant reads no record and cannot write one for the tenant`() {
        write(record())
        read(tenant = t2) shouldBe null
        // row security alone: the session of t2 asks for the rows of t1
        runtime(t2) { records(it, t1).read(doc, 3) } shouldBe null
        // the tenant predicate alone: the superuser is not filtered by row security
        PayloadDb.superuser().use { records(it, t2).read(doc, 3) } shouldBe null
        shouldThrow<DataAccessException> {
            runtime(t2) { records(it, t1).record(record(version = 4)) }
        }.sqlState() shouldBe "42501"
        read(4) shouldBe null
    }

    @Test
    fun `INV-AC-30261 the table refuses a value outside its bounds`() {
        listOf(
            record(version = 0),
            record().copy(specificationFamily = ""),
            record().copy(specificationRelease = ""),
            record().copy(mdePackIdentifier = ""),
            record().copy(mdePackVersion = ""),
            record(schematron = ""),
            record().copy(builtSha256 = sha.uppercase()),
            record().copy(builtSha256 = sha.dropLast(1)),
            record().copy(builtSha256 = sha + "0"),
            record().copy(builtSha256 = sha.dropLast(1) + "g"),
        ).forEach { bad -> shouldThrow<DataAccessException> { write(bad) }.sqlState() shouldBe "23514" }
    }
}
