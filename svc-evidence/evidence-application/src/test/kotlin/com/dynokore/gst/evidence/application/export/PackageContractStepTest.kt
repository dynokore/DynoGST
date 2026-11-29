package com.dynokore.gst.evidence.application.export

import com.dynokore.platform.evidencestore.EntityRef
import com.dynokore.platform.evidencestore.PeriodRef
import com.dynokore.platform.evidencestore.exportpackage.AssemblyResult
import com.dynokore.platform.evidencestore.exportpackage.AuditPackAssembler
import com.dynokore.platform.evidencestore.exportpackage.PackageCandidate
import com.dynokore.platform.evidencestore.exportpackage.PackageContentClass
import com.dynokore.platform.evidencestore.exportpackage.PackageFiles
import com.dynokore.platform.evidencestore.exportpackage.PackageItem
import com.dynokore.platform.evidencestore.exportpackage.PackageProblem
import com.dynokore.platform.evidencestore.exportpackage.PackageProblemCode
import com.dynokore.platform.evidencestore.exportpackage.PackageScope
import com.dynokore.platform.evidencestore.exportpackage.PackageSource
import com.dynokore.platform.evidencestore.exportpackage.PackageVerification
import com.dynokore.platform.evidencestore.exportpackage.PackageVerifier
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * INV-AC-27781: the pinned evidence-store is the contract version of the audit pack. The library does not check the
 * signature itself (that is INV-AC-1815), so the signature and key here are placeholders.
 */
class PackageContractStepTest {
    private val tenant = TenantId(UUID.fromString("abcdef01-2345-6789-abcd-ef0123456789"))
    private val entityPeriod = PackageScope.EntityPeriod(tenant, EntityRef("E1"), PeriodRef("2026-01"))
    private val generatedAt = Instant.parse("2026-11-15T01:02:03Z")
    private val report = "result: VERIFIED\n"
    private val signature = byteArrayOf(0x30, 0x00)
    private val keyPem = "-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----\n"
    private val candidates =
        PackageContentClass.entries.map { cls ->
            PackageCandidate(
                tenant,
                EntityRef("E1"),
                PeriodRef("2026-01"),
                PackageItem(cls, "${cls.directory}-1.txt", "$cls".toByteArray()),
            )
        }

    private fun signedPackage(): PackageFiles =
        AuditPackAssembler
            .assemble(
                entityPeriod,
                candidates,
                generatedAt,
                verificationReport = report,
                reportSignature = signature,
                verificationKeyPem = keyPem,
            ).shouldBeInstanceOf<AssemblyResult.Assembled>()
            .files

    private fun verify(
        files: PackageFiles,
        without: String? = null,
    ): PackageVerification =
        PackageVerifier.verify(
            object : PackageSource {
                override fun paths() = files.paths.toSet() - setOfNotNull(without)

                override fun read(path: String) = files.bytes(path)!!
            },
        )

    @Test
    fun `INV-AC-27781 an entity-and-period package with report, signature and key verifies`() {
        verify(signedPackage()).shouldBeInstanceOf<PackageVerification.Valid>()
    }

    @Test
    fun `INV-AC-27781 the same bag without the p7s is REPORT_SIGNATURE_INCOMPLETE`() {
        val files = signedPackage()
        val result = verify(files, without = "verification-report.p7s")
        result.shouldBeInstanceOf<PackageVerification.Invalid>().problems shouldContain
            PackageProblem(PackageProblemCode.REPORT_SIGNATURE_INCOMPLETE, "verification-report.p7s")
    }

    @Test
    fun `INV-AC-27781 a whole-tenant package with three nulls verifies`() {
        val result =
            AuditPackAssembler.assemble(
                PackageScope.WholeTenant(tenant),
                candidates,
                generatedAt,
                verificationReport = null,
                reportSignature = null,
                verificationKeyPem = null,
            )
        verify(result.shouldBeInstanceOf<AssemblyResult.Assembled>().files)
            .shouldBeInstanceOf<PackageVerification.Valid>()
    }

    @Test
    fun `INV-AC-27781 an entity-and-period assembly without a signature is refused`() {
        // report only: evidence-store before 3.0.0 accepts this call, so an older pin fails here
        shouldThrow<IllegalArgumentException> {
            AuditPackAssembler.assemble(
                entityPeriod,
                candidates,
                generatedAt,
                verificationReport = report,
                reportSignature = null,
                verificationKeyPem = null,
            )
        }.message!! shouldStartWith "reportSignature:"
    }
}
