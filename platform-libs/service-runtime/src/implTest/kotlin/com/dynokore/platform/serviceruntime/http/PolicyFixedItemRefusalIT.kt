package com.dynokore.platform.serviceruntime.http

import com.dynokore.platform.configresolver.ScopeLevel
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

/**
 * setPolicy over HTTP, onto config-resolver's real writer on PostgreSQL, refuses what is never an option
 * (INV-REQ-1247): a fixed item of INV-NOTE-3 §37.6, a customer-written rule script in any field of a selection, and a
 * body that is a script (negative testing of a server-side allow-list, OWASP ASVS V5.1). The user first sets an offered
 * option on each row the case uses, so no refusal comes from permission, scope or reason. A refusal leaves every column
 * of every stored setting row of the tenant as it was. The effective values are then unchanged too (inference: the
 * resolver reads only stored rows and the catalogue).
 */
class PolicyFixedItemRefusalIT : PolicyHttpBase() {
    /** A tenant, one user holding the permission of both rows used, and the rows its accepted settings stored. */
    private inner class Setter(
        image: String,
    ) {
        private val s = Service(image)
        private val token = s.user("u1", "E-1", roleSet = setOf("tenant.admin", "security.officer"))

        init {
            send("VP-12", body(RequestFields(option = "B"))).ok()
            send("VP-42", body(RequestFields(option = "LAST_N", value = "2"))).ok()
            rows() shouldHaveSize 2
        }

        fun body(selection: RequestFields): String =
            request(PolicyOp.SET, ScopeLevel.TENANT, s.tenant.toString(), selection = selection)

        private fun send(
            variationPoint: String,
            body: String,
        ): Answer = s.post(PolicyOp.SET.path(variationPoint), body, token)

        private fun rows() = s.h.settingRows(s.tenant.value)

        /** Sends [body] to [variationPoint], applies the expected refusal and compares the stored rows. */
        fun refusedStoringNothing(
            variationPoint: String,
            body: String,
            refusal: Answer.() -> Answer,
        ) {
            val before = rows()
            send(variationPoint, body).refusal()
            rows() shouldBe before
        }
    }

    /** [RULE_SCRIPT] as a JSON string, quotes included. */
    private val scriptJson: String get() = mapper.writeValueAsString(RULE_SCRIPT)

    @OnPostgres
    fun `INV-AC-29959 an option id standing for a fixed item is POL-011 and stores nothing`(image: String) {
        val setter = Setter(image)
        setter.refusedStoringNothing(
            "VP-12",
            setter.body(RequestFields(option = "ACCESS_POINT_SUCCESS_IS_ACKNOWLEDGEMENT")),
        ) { refused(PolicyErrorCode.UNKNOWN_OPTION) }
    }

    @OnPostgres
    fun `INV-AC-29959 a rule script as option id is POL-011 and stores nothing`(image: String) {
        val setter = Setter(image)
        setter.refusedStoringNothing(
            "VP-12",
            setter.body(RequestFields(option = scriptJson.removeSurrounding("\""))),
        ) { refused(PolicyErrorCode.UNKNOWN_OPTION) }
    }

    @OnPostgres
    fun `INV-AC-29959 a rule script as the value of an option that takes no value is POL-013`(image: String) {
        val setter = Setter(image)
        setter.refusedStoringNothing(
            "VP-12",
            setter.body(RequestFields(option = "B", value = scriptJson)),
        ) { refused(PolicyErrorCode.OUT_OF_BOUNDS) }
    }

    @OnPostgres
    fun `INV-AC-29959 a rule script as the value of an option that takes a whole number is POL-013`(image: String) {
        val setter = Setter(image)
        setter.refusedStoringNothing(
            "VP-42",
            setter.body(RequestFields(option = "LAST_N", value = scriptJson)),
        ) { refused(PolicyErrorCode.OUT_OF_BOUNDS) }
    }

    @OnPostgres
    fun `INV-AC-29959 a body that is a script and no JSON object is SRT-001 and stores nothing`(image: String) {
        Setter(image).refusedStoringNothing("VP-12", RULE_SCRIPT) { closed(ClosedErrorCode.CONTRACT_VIOLATION) }
    }

    private companion object {
        const val RULE_SCRIPT = "return doc.total > 0"
    }
}
