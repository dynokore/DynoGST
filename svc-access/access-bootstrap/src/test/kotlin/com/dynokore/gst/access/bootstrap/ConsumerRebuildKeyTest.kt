package com.dynokore.gst.access.bootstrap

import com.dynokore.gst.access.adapters.http.AuthoriseController
import com.dynokore.gst.access.contract.model.AuthoriseResponse
import com.dynokore.gst.access.domain.role.Role
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import java.util.UUID

/**
 * INV-AC-29171 (INV-REQ-1205): access-svc built against the gst-catalogue version that holds `consumer.rebuild`
 * answers it for the scope `platform`: of one identity per role of the closed role catalogue, ALLOW for exactly
 * `platform.engineer` in the form SAAS and exactly `deployment.operator` in the form PRIVATE (INV-Q-3663 A), the
 * private one only inside an approved diagnostic invitation (INV-REQ-888). The look-alike keys are DENY for both
 * holders. No row of access.role_grant or access.identity changes in any call. Grants and invitations are seeded test
 * data: the test proves the answer of authorise over them, not how an installation creates them.
 */
class ConsumerRebuildKeyTest {
    private val platform = "ffffffff-ffff-ffff-ffff-ffffffffffff"
    private val run = UUID.randomUUID().toString().take(8)

    private fun id(role: Role) = "user:${role.wire}-$run"

    private fun row(role: Role) {
        val identity = id(role)
        val ref = "GRT-" + UUID.randomUUID().toString().take(8)
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use {
                it.execute(
                    "insert into access.identity (id, tenant_id, identity_ref, grantee_kind, created_at, created_by, " +
                        "updated_at, updated_by, version) values (gen_random_uuid(), '$platform', '$identity', " +
                        "'STAFF', now(), 'mig', now(), 'mig', 0)",
                )
                it.execute(
                    "insert into access.role_grant (id, tenant_id, grant_ref, identity_ref, role, scope_level, " +
                        "scope_ref, valid_from, valid_until, status, grant_source, created_at, created_by, " +
                        "updated_at, updated_by, version) values (gen_random_uuid(), '$platform', '$ref', " +
                        "'$identity', '${role.wire}', 'TENANT', '$platform', now() - interval '1 day', " +
                        "now() + interval '30 days', 'ACTIVE', 'BY_HAND', now(), 'mig', now(), 'mig', 0)",
                )
            }
        }
    }

    private fun snapshot(): String =
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use { s ->
                listOf("access.role_grant", "access.identity").joinToString("|") { table ->
                    s.executeQuery("select * from $table order by id").use { r ->
                        val n = r.metaData.columnCount
                        val out = StringBuilder()
                        while (r.next()) (1..n).forEach { out.append(r.getString(it)).append(',') }
                        out.toString()
                    }
                }
            }
        }

    private fun removeRows() {
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use {
                it.execute("delete from access.elevation where requester_ref like '%-$run'")
                it.execute("delete from access.role_grant where identity_ref like '%-$run'")
                it.execute("delete from access.identity where identity_ref like '%-$run'")
            }
        }
    }

    /** Seeds one identity per role, runs [block], and requires both tables unchanged by it. */
    private fun inForm(
        form: String,
        block: (AuthoriseController) -> Unit,
    ) {
        BoundaryFixture
            .runner(catalogueMatrix = true, form = form, requirements = null)
            .run { context: AssertableWebApplicationContext ->
                context.startupFailure?.let { throw it }
                try {
                    assertThat(Role.entries).hasSize(ROLE_COUNT)
                    Role.entries.forEach { row(it) }
                    val before = snapshot()
                    block(context.getBean(AuthoriseController::class.java))
                    assertThat(snapshot()).isEqualTo(before)
                } finally {
                    removeRows()
                }
            }
    }

    private fun invite(roles: List<Role>) = roles.forEach { seedApprovedInvitation(platform, id(it)) }

    private fun AuthoriseController.ask(
        role: Role,
        permission: String,
    ): AuthoriseResponse = authorise(id(role), permission, "platform").body!!

    /** Asks for every role and requires the set answered ALLOW to equal [holders], in both directions. */
    private fun AuthoriseController.onlyAllows(holders: Set<Role>): Map<Role, AuthoriseResponse> {
        val answers = Role.entries.associateWith { ask(it, KEY) }
        val allowed = answers.filterValues { it.decision == AuthoriseResponse.Decision.ALLOW }.keys
        assertThat(allowed - holders).describedAs("allowed but not a ruled holder").isEmpty()
        assertThat(holders - allowed).describedAs("ruled holder not allowed").isEmpty()
        answers.forEach { (role, answer) ->
            if (role in holders) {
                assertThat(answer.role).describedAs(role.wire).isEqualTo(role.wire)
            } else {
                assertThat(answer.decision).describedAs(role.wire).isEqualTo(AuthoriseResponse.Decision.DENY)
                assertThat(answer.reasonCode).describedAs(role.wire).isNotBlank()
            }
        }
        return answers
    }

    private fun AuthoriseController.allowsNobodyForWantOfAnInvitation(state: String) {
        val operator = onlyAllows(emptySet()).getValue(Role.DEPLOYMENT_OPERATOR)
        assertThat(operator.reasonCode).describedAs(state).isEqualTo(NO_INVITATION)
    }

    private fun AuthoriseController.deniesLookAlikes() {
        listOf(Role.PLATFORM_ENGINEER, Role.DEPLOYMENT_OPERATOR).forEach { holder ->
            LOOK_ALIKES.forEach { key ->
                val answer = ask(holder, key)
                assertThat(answer.decision)
                    .describedAs("${holder.wire} $key")
                    .isEqualTo(AuthoriseResponse.Decision.DENY)
                assertThat(answer.reasonCode).describedAs("${holder.wire} $key").isNotBlank()
            }
        }
    }

    @Test
    fun `INV-AC-29171 only the platform engineer may rebuild a consumer in SAAS`() {
        inForm("SAAS") { it.onlyAllows(setOf(Role.PLATFORM_ENGINEER)) }
    }

    @Test
    fun `INV-AC-29171 only an invited deployment operator may rebuild a consumer in PRIVATE`() =
        inForm("PRIVATE") { api ->
            api.allowsNobodyForWantOfAnInvitation("state 1, no invitation")
            invite(Role.entries - Role.DEPLOYMENT_OPERATOR)
            api.allowsNobodyForWantOfAnInvitation("state 2, every identity but the operator invited")
            invite(listOf(Role.DEPLOYMENT_OPERATOR))
            api.onlyAllows(setOf(Role.DEPLOYMENT_OPERATOR))
        }

    @Test
    fun `INV-AC-29171 look-alike rebuild keys get DENY for both holders in SAAS`() =
        inForm("SAAS") { it.deniesLookAlikes() }

    @Test
    fun `INV-AC-29171 look-alike rebuild keys get DENY for both invited holders in PRIVATE`() =
        inForm("PRIVATE") { api ->
            invite(Role.entries)
            api.deniesLookAlikes()
        }

    private companion object {
        const val KEY = "consumer.rebuild"
        const val ROLE_COUNT = 19
        const val NO_INVITATION = "NO_INVITATION"
        val LOOK_ALIKES = listOf("consumer.rebuilds", "consumer-rebuild", "Consumer.Rebuild", "consumer.rebuild.full")
    }
}
