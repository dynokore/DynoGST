package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.application.identity.BackdatedCorrections
import com.dynokore.gst.masterdata.application.identity.ConcurrentProposalConflict
import com.dynokore.gst.masterdata.application.identity.ConfirmIdentityTripleChange
import com.dynokore.gst.masterdata.application.identity.ConfirmerAuthority
import com.dynokore.gst.masterdata.application.identity.PendingChangeRepository
import com.dynokore.gst.masterdata.application.identity.ProposalOutcome
import com.dynokore.gst.masterdata.application.identity.ProposeIdentityTripleChange
import com.dynokore.gst.masterdata.application.identity.ReadActiveIdentityTriples
import com.dynokore.gst.masterdata.application.identity.TripleRepository
import com.dynokore.gst.masterdata.contract.model.ConfigureIdentityTripleRequest
import com.dynokore.gst.masterdata.domain.identity.EntityRef
import com.dynokore.gst.masterdata.domain.identity.PendingChange
import com.dynokore.gst.masterdata.domain.identity.PersonRef
import com.dynokore.gst.masterdata.domain.identity.TripleVersion
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.tenancykernel.TenantContextImpl
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** `configureIdentityTriple` when its proposal loses to a concurrent one of the same key. */
class IdentityTripleConcurrentProposalTest {
    private val tx =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T = block()
        }

    /** Loses every proposal, with a database message that names the index and the submitted values. */
    private val losing =
        object : PendingChangeRepository {
            override fun propose(
                version: TripleVersion,
                proposedBy: PersonRef,
            ): ProposalOutcome =
                throw ConcurrentProposalConflict(
                    SQLException(
                        "duplicate key value violates unique constraint \"$INDEX\": " +
                            "$SENDER, $SUPPLIER, $GSTN",
                        "23505",
                    ),
                )

            override fun find(
                entity: EntityRef,
                changeRef: String,
            ): PendingChange? = error("not asked")

            override fun markConfirmed(
                change: PendingChange,
                confirmedBy: PersonRef,
            ): Boolean = error("not asked")
        }

    private val triples =
        object : TripleRepository {
            override fun versions(
                entity: EntityRef,
                constitution: com.dynokore.gst.masterdata.domain.identity.Constitution,
            ): List<TripleVersion> = error("not asked")

            override fun allVersions(): List<TripleVersion> = error("not asked")

            override fun save(
                version: TripleVersion,
                proposedBy: PersonRef,
                confirmedBy: PersonRef,
            ) = error("not asked")
        }

    private val tenants = TenantContextImpl()
    private val controller =
        IdentityTriplesController(
            ProposeIdentityTripleChange(tx, losing),
            ConfirmIdentityTripleChange(
                tx,
                losing,
                triples,
                ConfirmerAuthority({ error("not asked") }, { _, _ -> error("not asked") }),
                BackdatedCorrections(triples, Clock.systemUTC(), { error("not asked") }, { error("not asked") }),
            ),
            tenants,
            { _, _ -> error("not asked") },
            ReadActiveIdentityTriples(tx, triples, Clock.systemUTC()),
        )

    @Test
    fun `INV-AC-30694 a proposal that loses the overlap is answered 409 SRT-008 and echoes nothing`() {
        val request =
            ConfigureIdentityTripleRequest(
                senderId = SENDER,
                supplierId = SUPPLIER,
                supplierGstn = GSTN,
                effectiveFrom = LocalDate.of(2026, 1, 1),
                constitution = "COMPANY",
            )

        val thrown =
            catchThrowable {
                tenants.bind(TenantId(UUID.randomUUID()), "person-proposer") {
                    controller.configureIdentityTriple("E-001", UUID.randomUUID(), request)
                }
            }

        assertThat(thrown).isInstanceOf(ApiRefusal::class.java)
        val refusal = thrown as ApiRefusal
        assertThat(refusal.code).isEqualTo(ClosedErrorCode.STALE_AGGREGATE)
        val answer = ApiRefusalAdvice().refuse(refusal)
        assertThat(answer.statusCode.value()).isEqualTo(409)
        assertThat(answer.body)
            .contains("SRT-008")
            .doesNotContain(INDEX, SENDER, SUPPLIER, GSTN)
    }

    private companion object {
        const val INDEX = "identity_triple_change_one_pending"
        const val SENDER = "SENDER-SUBMITTED"
        const val SUPPLIER = "SUPPLIER-SUBMITTED"
        const val GSTN = "M90000009Z"
    }
}
