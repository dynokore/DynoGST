package com.dynokore.gst.access.adapters.token

import com.dynokore.gst.access.application.token.IssueAccessTokenUseCase
import com.dynokore.gst.access.application.token.TokenSettings
import com.dynokore.gst.access.application.token.VerificationKeyRegistry
import com.dynokore.gst.access.domain.grant.TenantRef
import com.dynokore.gst.access.domain.principal.MachinePermissionSets
import com.dynokore.gst.access.domain.principal.PrincipalStatus
import com.dynokore.gst.access.domain.principal.PrincipalType
import com.dynokore.gst.access.domain.principal.ServicePrincipal
import com.dynokore.platform.serviceruntime.binding.Secret
import com.dynokore.platform.serviceruntime.binding.SecretRef
import com.dynokore.platform.serviceruntime.binding.SecretStore
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** INV-AC-30255 (signing side), INV-REQ-587: the claim `calling_system` on the decoded payload. */
class NimbusAccessTokenSignerCallingSystemTest {
    private val generated = ECKeyGenerator(Curve.P_256).generate().toJSONString()

    private val store =
        object : SecretStore {
            override fun read(ref: SecretRef): Secret = Secret(generated)
        }

    private val useCase =
        IssueAccessTokenUseCase(
            signer = NimbusAccessTokenSigner(store),
            registry = VerificationKeyRegistry { it },
            sets = MachinePermissionSets.STANDARD,
            settings = TokenSettings("iss", "aud", Duration.ofSeconds(900), Duration.ofDays(30)),
            clock = Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC),
        )

    /** Every type stores a callingSystem here, and it differs from the principal ref. */
    private fun payloadOf(type: PrincipalType): Map<String, Any> {
        val principal =
            ServicePrincipal("ref-$type", TenantRef("t1"), type, "s", "System of $type", PrincipalStatus.ACTIVE, 1)
        return SignedJWT.parse(useCase.issue(principal).accessToken).payload.toJSONObject()
    }

    @Test
    fun `INV-AC-30255 only the filing-workflow payload has calling_system, equal to the stored value`() {
        // the list holds (claim present, claim value) per type, so an absent claim differs from a null one
        val expected =
            PrincipalType.entries.associateWith { type ->
                val filing = type == PrincipalType.FILING_WORKFLOW
                filing to "System of FILING_WORKFLOW".takeIf { filing }
            }
        val actual =
            PrincipalType.entries.associateWith { type ->
                val payload = payloadOf(type)
                payload.containsKey("calling_system") to payload["calling_system"]
            }

        assertEquals(expected, actual)
    }
}
