package com.dynokore.gst.access.application.token

import com.dynokore.gst.access.domain.grant.TenantRef
import com.dynokore.gst.access.domain.principal.MachinePermissionSets
import com.dynokore.gst.access.domain.principal.PrincipalStatus
import com.dynokore.gst.access.domain.principal.PrincipalType
import com.dynokore.gst.access.domain.principal.ServicePrincipal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** INV-AC-30255 (issuing side), INV-REQ-587: only filing-workflow claims carry the stored callingSystem. */
class IssueAccessTokenCallingSystemTest {
    private val claims = mutableListOf<AccessTokenClaims>()

    private val signer =
        AccessTokenSigner {
            object : SigningSession {
                override val kid = "k1"
                override val alg = "ES256"
                override val publicKey = "cHVi"

                override fun sign(claims: AccessTokenClaims): String {
                    this@IssueAccessTokenCallingSystemTest.claims += claims
                    return "t"
                }
            }
        }

    private val useCase =
        IssueAccessTokenUseCase(
            signer = signer,
            registry = VerificationKeyRegistry { it },
            sets = MachinePermissionSets.STANDARD,
            settings = TokenSettings("iss", "aud", Duration.ofSeconds(900), Duration.ofDays(30)),
            clock = Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC),
        )

    /** Every type stores a callingSystem here, and it differs from the principal ref. */
    private fun issuedCallingSystem(type: PrincipalType): String? {
        claims.clear()
        useCase.issue(
            ServicePrincipal("ref-$type", TenantRef("t1"), type, "s", "System of $type", PrincipalStatus.ACTIVE, 1),
        )
        return claims.single().callingSystem
    }

    @Test
    fun `INV-AC-30255 only the filing-workflow claims carry the stored callingSystem of the principal`() {
        val expected =
            PrincipalType.entries.associateWith { type ->
                "System of FILING_WORKFLOW".takeIf { type == PrincipalType.FILING_WORKFLOW }
            }

        assertEquals(expected, PrincipalType.entries.associateWith { issuedCallingSystem(it) })
    }
}
