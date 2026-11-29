package com.dynokore.gst.access.application.idp

import com.dynokore.gst.access.application.grant.AuthorityChangePublisher
import com.dynokore.gst.access.application.grant.GrantAudit
import com.dynokore.gst.access.application.grant.GrantAuditEntry
import com.dynokore.gst.access.application.grant.GrantRepository
import com.dynokore.gst.access.application.separation.ConflictingRolePairs
import com.dynokore.gst.access.domain.grant.EntityRef
import com.dynokore.gst.access.domain.grant.Scope
import com.dynokore.gst.access.domain.grant.TenantRef
import com.dynokore.gst.access.domain.role.Role
import com.dynokore.gst.access.domain.role.RoleCatalogue
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** INV-AC-2589: the audit entry of a `mapIdpGroup` call, over fake ports; the group of every call has no member. */
class MapIdpGroupAuditTest {
    private val tenant = TenantRef("T-1")
    private val day = LocalDate.parse("2026-10-28")
    private val entity: Scope = Scope.Entity(EntityRef("ENT-1"))
    private val entries = mutableListOf<GrantAuditEntry>()

    private class FakeMappings : IdpGroupMappings {
        val stored = mutableListOf<IdpGroupMapping>()

        override fun find(ref: String) = stored.singleOrNull { it.ref == ref }

        override fun findActive(
            idpGroup: String,
            role: Role,
            scope: Scope,
        ) = stored.singleOrNull { it.idpGroup == idpGroup && it.role == role && it.scope == scope }

        override fun listActive() = stored.toList()

        override fun insert(
            idpGroup: String,
            role: Role,
            scope: Scope,
            validFrom: LocalDate,
            validTo: LocalDate?,
        ) = IdpGroupMapping("MAP-NEW-${stored.size}", idpGroup, role, scope, validFrom, validTo).also { stored.add(it) }

        override fun remove(ref: String) = error("mapIdpGroup removes nothing")
    }

    private val mappings = FakeMappings()

    /** A collaborator that fails the test on any call. */
    private inline fun <reified T : Any> failing(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            throw AssertionError("a collaborator was called: ${T::class.simpleName}.${method.name}")
        } as T

    private val directTx =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T = block()
        }

    private fun useCase() =
        MapIdpGroupUseCase(
            IdpGroupCollaborators(
                directTx,
                mappings,
                DirectoryGroupMembers { emptySet() },
                Clock.fixed(Instant.parse("2026-10-28T00:00:00Z"), ZoneOffset.UTC),
            ),
            failing<GrantRepository>(),
            IdpProvisioningEffects(
                failing<AuthorityChangePublisher>(),
                object : GrantAudit {
                    override fun record(entry: GrantAuditEntry) {
                        entries.add(entry)
                    }
                },
                RoleCatalogue.ALL,
                MappedGrants { emptyList() },
                failing<ConflictingRolePairs>(),
            ),
        )

    private fun command(
        role: String = "tax.operator",
        scope: Scope? = entity,
        validTo: LocalDate? = null,
    ) = MapIdpGroupCommand("IDN-ADM", tenant, "grp", role, scope, day, validTo)

    @Test
    fun `INV-AC-2589 a refused mapIdpGroup records no entry`() {
        val outcomes =
            listOf(
                command(scope = null),
                command(role = "no.such.role"),
                command(role = "platform.support"),
                command(validTo = day),
            ).map { useCase().handle(it) }
        assertEquals(
            listOf(
                MapIdpGroupOutcome.ScopeMissing,
                MapIdpGroupOutcome.UnknownRole("no.such.role"),
                MapIdpGroupOutcome.OperatorRoleRefused,
                MapIdpGroupOutcome.WindowInvalid,
            ),
            outcomes,
        )
        assertEquals(emptyList<GrantAuditEntry>(), entries)
    }

    @Test
    fun `INV-AC-2589 a repeated mapIdpGroup records exactly one entry, whose prior state holds the mapping`() {
        useCase().handle(command())
        entries.clear()
        val repeat = useCase().handle(command())
        assertEquals(MapIdpGroupOutcome.Mapped(mappings.stored.single(), repeated = true), repeat)
        assertEquals(
            listOf(
                GrantAuditEntry(
                    "IDN-ADM",
                    "mapIdpGroup",
                    "tenant:T-1 idpGroup:grp",
                    "tenant:T-1 role:tax.operator scope:ENTITY:ENT-1 idpGroup:grp",
                    """{"mappings":[{"ref":"MAP-NEW-0","role":"tax.operator","scope":"ENTITY:ENT-1",""" +
                        """"validFrom":"2026-10-28","validTo":null}]}""",
                ),
            ),
            entries,
        )
    }

    @Test
    fun `INV-AC-2589 the first mapping of a group records an empty prior state`() {
        mappings.stored.add(IdpGroupMapping("MAP-1", "grp2", Role.AUDITOR, entity, day, null))
        useCase().handle(command())
        assertEquals("""{"mappings":[]}""", entries.single().priorStateJson)
    }

    @Test
    fun `INV-AC-2589 the prior state is ordered by ref and escapes its text values`() {
        val odd: Scope = Scope.Entity(EntityRef("E\"\\\n\u001f"))
        mappings.stored.add(IdpGroupMapping("MAP-2", "grp", Role.AUDITOR, odd, day, day.plusDays(1)))
        mappings.stored.add(IdpGroupMapping("MAP-1", "grp", Role.TAX_APPROVER, Scope.Tenant(tenant), day, null))
        useCase().handle(command())
        assertEquals(
            """{"mappings":[{"ref":"MAP-1","role":"tax.approver","scope":"TENANT:T-1",""" +
                """"validFrom":"2026-10-28","validTo":null},""" +
                """{"ref":"MAP-2","role":"auditor","scope":"ENTITY:E\"\\\u000a\u001f",""" +
                """"validFrom":"2026-10-28","validTo":"2026-10-29"}]}""",
            entries.single().priorStateJson,
        )
    }
}
