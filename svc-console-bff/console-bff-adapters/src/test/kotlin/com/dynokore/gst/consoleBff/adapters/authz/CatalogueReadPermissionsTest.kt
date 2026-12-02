package com.dynokore.gst.consoleBff.adapters.authz

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** INV-AC-26979: the read-permission table matches a concrete path to one entry by whole segments, else refuses. */
class CatalogueReadPermissionsTest {
    private val table = CatalogueReadPermissions()

    @Test
    fun `INV-AC-26979 a concrete override preview path maps to exception view and names no entity`() {
        table.keyFor("GET", PATH) shouldBe "exception.view"
        table.keyFor("GET", PATH) { null } shouldBe "exception.view"
        table.entityParameterFor("GET", PATH) shouldBe null
        table.entityPathVariableFor("GET", PATH) shouldBe null
        table.entityRefFor("GET", PATH) shouldBe null
        table.admitsAnyEntityFor("GET", PATH) shouldBe false
    }

    @Test
    fun `INV-AC-26979 the override preview look-alike paths and another method are unmapped`() {
        for (path in listOf(
            "/bff/exceptions//override-preview",
            "/bff/exceptions/a/b/override-preview",
            "/bff/exceptions/override-preview",
            "/bff/exceptions/x/override-preview/",
            "/bff/exceptions/x/Override-Preview",
            "/bff/exceptions/x/override",
            "/bff/exception/x/override-preview",
            "/v1/exceptions/x/override-preview",
        )) {
            table.keyFor("GET", path) shouldBe null
            table.keyFor("GET", path) { null } shouldBe null
            table.entityParameterFor("GET", path) shouldBe null
        }
        table.keyFor("POST", PATH) shouldBe null
        table.keyFor("get", PATH) shouldBe null
    }

    @Test
    fun `INV-AC-27713 a concrete period override preview path maps to exception view and names no entity`() {
        table.keyFor("GET", PERIOD_PATH) shouldBe "exception.view"
        table.keyFor("GET", PERIOD_PATH) { null } shouldBe "exception.view"
        table.entityParameterFor("GET", PERIOD_PATH) shouldBe null
        table.entityPathVariableFor("GET", PERIOD_PATH) shouldBe null
        table.entityRefFor("GET", PERIOD_PATH) shouldBe null
        table.admitsAnyEntityFor("GET", PERIOD_PATH) shouldBe false
    }

    @Test
    fun `INV-AC-27713 the period override preview look-alike paths are unmapped`() {
        for (path in listOf(
            "/bff/exceptions//period-override-preview",
            "/bff/exceptions/a/b/period-override-preview",
            "/bff/exceptions/period-override-preview",
            "/bff/exceptions/x/period-override-preview/",
            "/bff/exceptions/x/Period-Override-Preview",
            "/bff/exceptions/x/period-override",
            "/v1/exceptions/x/period-override-preview",
        )) {
            table.keyFor("GET", path) shouldBe null
            table.keyFor("GET", path) { null } shouldBe null
            table.entityParameterFor("GET", path) shouldBe null
        }
    }

    @Test
    fun `INV-AC-27713 the sibling path still maps to the entry of getOverridePreview, told apart by operation id`() {
        table.keyFor("GET", "/bff/exceptions/x/override-preview") shouldBe "exception.view"
        val entries = CatalogueReadPermissions.ENTRIES
        entries.single { it.operationId == "getOverridePreview" }.pathTemplate shouldBe
            "/bff/exceptions/{id}/override-preview"
        entries.single { it.operationId == "getPeriodOverridePreview" } shouldBe
            CatalogueReadPermissions.Entry(
                "GET",
                "/bff/exceptions/{id}/period-override-preview",
                "getPeriodOverridePreview",
                "exception.view",
            )
    }

    @Test
    fun `INV-AC-26979 a request that two entries match is ambiguous and unmapped in every lookup`() {
        val first =
            CatalogueReadPermissions.Entry("GET", "/x/{id}/y", "first", "key.a", entityParameter = "entity")
        val second = CatalogueReadPermissions.Entry("GET", "/x/z/{name}", "second", "key.a")
        val third = CatalogueReadPermissions.Entry("GET", "/x/{id}/{name}", "third", "key.a")
        // the domain-keyed route also matches: an ambiguity never falls through to it
        val domain =
            CatalogueReadPermissions.DomainEntry("GET", "/x/{id}/y", "domainOp", "d", mapOf("a" to "key.b"))
        for (entries in listOf(listOf(first, third), listOf(third, first), listOf(first, first))) {
            val ambiguous = CatalogueReadPermissions(domainEntries = listOf(domain), entries = entries)
            ambiguous.keyFor("GET", "/x/q/y") shouldBe null
            ambiguous.keyFor("GET", "/x/q/y") { "a" } shouldBe null
            ambiguous.entityParameterFor("GET", "/x/q/y") shouldBe null
        }
        // two templates that overlap on one path only stay mapped everywhere else
        val overlapping = CatalogueReadPermissions(entries = listOf(first, second))
        overlapping.keyFor("GET", "/x/z/y") shouldBe null
        overlapping.keyFor("GET", "/x/q/y") shouldBe "key.a"
        overlapping.keyFor("GET", "/x/z/w") shouldBe "key.a"
    }

    @Test
    fun `INV-AC-26979 a name segment needs a name and every other template segment is compared as text`() {
        for (literal in listOf("{}", "{id", "id}", "*", "**", "i.*")) {
            val one =
                CatalogueReadPermissions(
                    entries = listOf(CatalogueReadPermissions.Entry("GET", "/x/$literal", "op", "key.a")),
                )
            one.keyFor("GET", "/x/$literal") shouldBe "key.a"
            one.keyFor("GET", "/x/id") shouldBe null
        }
        // no decoding and no trimming
        table.keyFor("GET", "/bff/exceptions/x/override%2Dpreview") shouldBe null
        table.keyFor("GET", "/bff/exceptions/x/override-preview ") shouldBe null
        table.keyFor("GET", " $PATH") shouldBe null
        table.keyFor("GET", "/bff/exceptions/x%2Fy/override-preview") shouldBe "exception.view"
    }

    @Test
    fun `INV-AC-26979 the getExceptions entry is unchanged`() {
        CatalogueReadPermissions.ENTRIES.single { it.operationId == "getExceptions" } shouldBe
            CatalogueReadPermissions.Entry(
                "GET",
                "/v1/exceptions",
                "getExceptions",
                "exception.view",
                entityListRead = true,
            )
    }

    private companion object {
        const val PERIOD_PATH = "/bff/exceptions/3fa85f64-5717-4562-b3fc-2c963f66afa6/period-override-preview"
        const val PATH = "/bff/exceptions/3fa85f64-5717-4562-b3fc-2c963f66afa6/override-preview"
    }
}
