package com.dynokore.gst.payload.adapters

import com.dynokore.platform.serviceruntime.http.IdempotencySchema
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * INV-AC-30304 (INV-T-30305): the idempotency migration is the output of service-runtime's `IdempotencySchema.ddl` of
 * the pinned platform-libs version after its header comment. A change of the generator, or an edit by hand, fails here.
 * A database migrated through all versions holds the table once.
 */
class IdempotencyMigrationTest {
    private val file = "db/migration/V202612011300__payload_idempotency.sql"

    private fun body(text: String): String = text.lines().dropWhile { it.startsWith("--") }.joinToString("\n")

    private val generated: String
        get() = IdempotencySchema.ddl(PayloadDb.SCHEMA, PayloadDb.RUNTIME, PayloadDb.SYS)

    private val text: String
        get() = checkNotNull(javaClass.classLoader.getResource(file)) { "$file is missing" }.readText()

    @Test
    fun `INV-AC-30304 the idempotency migration holds exactly the service-runtime DDL of the pinned version`() {
        body(text).trim() shouldBe generated.trim()
    }

    @Test
    fun `INV-AC-30304 one added space or one changed role name in the idempotency migration is a difference`() {
        val spaced = text.replaceFirst("create table", "create  table")
        (spaced != text) shouldBe true
        (body(spaced).trim() == generated.trim()) shouldBe false
        val renamed = text.replaceFirst("to payload_runtime", "to payload_runtimes")
        (renamed != text) shouldBe true
        (body(renamed).trim() == generated.trim()) shouldBe false
    }

    @Test
    fun `INV-AC-30304 a database migrated through all versions holds the idempotency table exactly once`() {
        PayloadDb.superuser().use { connection ->
            connection.createStatement().use { s ->
                s
                    .executeQuery(
                        "select count(*) from pg_tables where schemaname = 'payload' " +
                            "and tablename = 'idempotency_key'",
                    ).use {
                        it.next()
                        it.getInt(1) shouldBe 1
                    }
            }
        }
    }
}
