package com.dynokore.platform.serviceruntime.http

import com.dynokore.platform.configresolver.ConstraintVerdict
import com.dynokore.platform.configresolver.PolicyRefusal
import com.dynokore.platform.configresolver.PolicyRefused
import com.dynokore.platform.configresolver.ScopeLevel
import com.dynokore.platform.configresolver.SelectedOption
import com.dynokore.platform.configresolver.SettingTarget
import com.dynokore.platform.configresolver.ValueConstraints
import com.dynokore.platform.configresolver.VariationPointKey
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * INV-T-30028 (INV-AC-30027) through the mounted servlet over the real writer on PostgreSQL: the only refusal text a
 * caller receives is the non-blank reason of the owning service's `Refuse` verdict on the set command, as the problem
 * `detail` (RFC 9457 section 3.1.4). Every other refusal has no `detail` member (OWASP ASVS V7.4.1).
 */
class PolicyRefusalDetailIT : PolicyHttpBase() {
    private val reason = "the chosen value is not one this service can apply"

    /** The owning service's value check, answering with [answer] and counting its calls. */
    private class Check(
        private val answer: () -> ConstraintVerdict?,
    ) : ValueConstraints {
        val calls = AtomicInteger()

        override fun check(
            target: SettingTarget,
            key: VariationPointKey,
            selected: List<SelectedOption>,
            onDate: LocalDate,
        ): ConstraintVerdict? {
            calls.incrementAndGet()
            return answer()
        }
    }

    private fun refusing(text: String = reason) = Check { ConstraintVerdict.Refuse(text) }

    private fun Service.admin() = user("u1", roleSet = setOf("tenant.admin"))

    private fun Service.body(op: PolicyOp) =
        request(op, ScopeLevel.TENANT, tenant.toString(), selection = RequestFields("CHECKED", "\"v\""))

    private fun Service.send(
        op: PolicyOp,
        token: String,
        key: String = UUID.randomUUID().toString(),
    ) = post(op.path(Fixtures.OWNER_CHECKED.value), body(op), token, key)

    private fun Answer.refusedWithoutDetail() {
        refused(PolicyErrorCode.CONSTRAINT_REFUSED).conforms()
        body.has("detail") shouldBe false
    }

    @OnPostgres
    fun `INV-AC-30027 (a) a Refuse verdict is 422 POL-014 whose detail equals the reason`(image: String) {
        val check = refusing()
        val s = Service(image, constraints = check)
        val answer = s.send(PolicyOp.SET, s.admin()).refused(PolicyErrorCode.CONSTRAINT_REFUSED).conforms()
        answer.status shouldBe 422
        answer.body.get("code").asString() shouldBe "POL-014"
        answer.body.get("detail").asString() shouldBe reason
        check.calls.get() shouldBe 1
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (b) a check that throws is 422 POL-014 with no detail`(image: String) {
        val check = Check { throw IllegalStateException(reason) }
        val s = Service(image, constraints = check)
        val answer = s.send(PolicyOp.SET, s.admin())
        answer.refusedWithoutDetail()
        answer.body.toString() shouldNotContain "IllegalStateException"
        answer.body.toString() shouldNotContain reason
        check.calls.get() shouldBe 1
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (b) a check that returns no verdict is 422 POL-014 with no detail`(image: String) {
        val check = Check { null }
        val s = Service(image, constraints = check)
        s.send(PolicyOp.SET, s.admin()).refusedWithoutDetail()
        check.calls.get() shouldBe 1
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (c) a refusal the service throws itself without an owner reason has no detail`(image: String) {
        val s = Service(image, constraints = refusing())
        val own = "needs the permission vp-51.set after IllegalStateException"
        s.writer.before = {
            throw PolicyRefused(PolicyRefusal.CONSTRAINT_REFUSED, Fixtures.OWNER_CHECKED, own)
        }
        val answer = s.send(PolicyOp.SET, s.admin())
        answer.refusedWithoutDetail()
        answer.body.toString() shouldNotContain "vp-51.set"
        answer.body.toString() shouldNotContain "IllegalStateException"
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (c) an owner reason on a refusal of another code is not sent`(image: String) {
        val s = Service(image)
        s.writer.before = {
            throw PolicyRefused(PolicyRefusal.OUT_OF_BOUNDS, Fixtures.OWNER_CHECKED, reason, ownerReason = reason)
        }
        val answer = s.send(PolicyOp.SET, s.admin()).refused(PolicyErrorCode.OUT_OF_BOUNDS).conforms()
        answer.body.has("detail") shouldBe false
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (d) a blank reason gives no detail`(image: String) {
        for (blank in listOf("", "   ", "\t\n")) {
            val check = refusing(blank)
            val s = Service(image, constraints = check)
            s.send(PolicyOp.SET, s.admin()).refusedWithoutDetail()
            check.calls.get() shouldBe 1
            s.stored() shouldBe 0
        }
    }

    @OnPostgres
    fun `INV-AC-30027 (e) a caller without the permission is 403, sees no reason and the check is not called`(
        image: String,
    ) {
        val check = refusing()
        val s = Service(image, constraints = check)
        val answer = s.send(PolicyOp.SET, s.user("u2")).refused(PolicyErrorCode.ROLE_NOT_ALLOWED).conforms()
        answer.status shouldBe 403
        answer.body.has("detail") shouldBe false
        answer.body.toString() shouldNotContain reason
        check.calls.get() shouldBe 0
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (e) a caller the replica denies is 403 SRT-004, sees no reason and the check is not called`(
        image: String,
    ) {
        val check = refusing()
        val denying =
            AuthorityReplica(Clock.systemUTC(), OperationRoleMap { emptyMap() }, fallback = { _, _ ->
                FallbackResult.Found(AuthorityVerdict(false))
            })
        val s = Service(image, authority = denying, constraints = check)
        val answer = s.send(PolicyOp.SET, s.user("u2")).closed(ClosedErrorCode.ACCESS_DENIED)
        answer.body.has("detail") shouldBe false
        answer.body.toString() shouldNotContain reason
        check.calls.get() shouldBe 0
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (f) an acknowledgement the check refuses is 422 POL-014 with no detail`(image: String) {
        val check = refusing()
        val s = Service(image, constraints = check)
        // asked before the acknowledge permission is decided, so with and without it the answer holds no reason
        for (token in listOf(s.admin(), s.user("u2"))) {
            val answer = s.send(PolicyOp.ACK, token)
            answer.refusedWithoutDetail()
            answer.body.toString() shouldNotContain reason
        }
        check.calls.get() shouldBe 2
        s.stored() shouldBe 0
    }

    @OnPostgres
    fun `INV-AC-30027 (g) a replay with the same Idempotency-Key answers the same body`(image: String) {
        val check = refusing()
        val s = Service(image, constraints = check)
        val token = s.admin()
        val key = UUID.randomUUID().toString()
        val first = s.send(PolicyOp.SET, token, key).refused(PolicyErrorCode.CONSTRAINT_REFUSED).conforms()
        first.body.get("detail").asString() shouldBe reason
        val replay = s.send(PolicyOp.SET, token, key).refused(PolicyErrorCode.CONSTRAINT_REFUSED).conforms()
        replay.body shouldBe first.body
        s.writer.calls shouldBe 1
        check.calls.get() shouldBe 1
        s.stored() shouldBe 0
    }
}
