package com.dynokore.gst.canonical.application.document

import com.dynokore.gst.canonical.application.inbound.InboundEventStore
import com.dynokore.gst.canonical.application.netting.DeclaredCreditNotes
import com.dynokore.gst.canonical.application.netting.NetCreditNoteRef
import com.dynokore.gst.canonical.application.netting.NetDerivationDocuments
import com.dynokore.gst.canonical.application.netting.NetDerivationRecords
import com.dynokore.gst.canonical.application.netting.NetDerivedVersions
import com.dynokore.gst.canonical.application.netting.NetRederivation
import com.dynokore.gst.canonical.domain.document.Direction
import com.dynokore.gst.canonical.domain.document.DocumentState
import com.dynokore.gst.canonical.domain.document.NewDocument
import com.dynokore.gst.canonical.domain.document.NewVersion
import com.dynokore.gst.canonical.domain.document.ScopeVerdict
import com.dynokore.gst.canonical.domain.inbound.BuyerDisposition
import com.dynokore.gst.canonical.domain.inbound.Existing
import com.dynokore.gst.canonical.domain.inbound.FallbackKey
import com.dynokore.gst.canonical.domain.inbound.InboundEvent
import com.dynokore.gst.canonical.domain.inbound.UuidKey
import com.dynokore.gst.canonical.domain.netting.Derived
import com.dynokore.gst.canonical.domain.netting.DocumentFunction
import com.dynokore.platform.serviceruntime.persistence.UpdateOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.util.UUID

class RowWritingResultBuilderTest {
    private val t1 = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
    private val d1 = UUID.fromString("00000000-0000-0000-0000-0000000000d1")
    private val d2 = UUID.fromString("00000000-0000-0000-0000-0000000000d2")
    private val uE = UUID.fromString("00000000-0000-0000-0000-0000000000e1")
    private val uP = UUID.fromString("00000000-0000-0000-0000-0000000000b1")
    private val date = LocalDate.parse("2026-03-20")

    private val calls = mutableListOf<String>()
    private val inserted = mutableListOf<NewDocument>()
    private val versionCalls = mutableListOf<Triple<UUID, Int, NewVersion>>()
    private val staged = mutableListOf<CanonicalVersionCreatedFacts>()
    private var conflict = false
    private val appended = mutableListOf<UUID>()

    private val store =
        object : DocumentStore {
            override fun insert(
                document: NewDocument,
                link: SourceLink,
            ) {
                calls += "insert"
                inserted += document
            }

            override fun createVersion(
                docUuid: UUID,
                expectedVersion: Int,
                version: NewVersion,
                link: SourceLink,
            ): UpdateOutcome {
                calls += "createVersion"
                versionCalls += Triple(docUuid, expectedVersion, version)
                return if (conflict) UpdateOutcome.Conflict else UpdateOutcome.Updated(expectedVersion + 1L)
            }

            override fun rebuildDerived(
                docUuid: UUID,
                version: Int,
            ) = error("not used")

            override fun versionKeys(tenantId: UUID) = error("not used")

            override fun readWindow(
                tenantId: UUID,
                entityId: UUID,
                from: LocalDate,
                to: LocalDate,
                pageSize: Int,
                afterDocUuid: UUID?,
            ) = error("not used")
        }

    private val publisher =
        object : CanonicalVersionCreatedPublisher {
            override fun stage(facts: CanonicalVersionCreatedFacts) {
                calls += "stage"
                staged += facts
            }
        }
    private val refs =
        object : DocumentAggregateRefs {
            override fun aggregateIdOf(docUuid: UUID): String? = null

            override fun bind(
                docUuid: UUID,
                aggregateId: String,
            ): Boolean = true
        }
    private val versionWriter = CanonicalVersionWriter(store, publisher, refs)
    private val noRederivation =
        NetRederivation(
            records =
                object : NetDerivationRecords {
                    override fun record(
                        docUuid: UUID,
                        version: Int,
                        baseVersion: Int,
                        creditNotes: List<NetCreditNoteRef>,
                    ) = error("not used")

                    override fun recordOf(
                        docUuid: UUID,
                        version: Int,
                    ): NetDerivationFact? = null
                },
            documents =
                object : NetDerivationDocuments {
                    override fun currentVersion(docUuid: UUID) = error("not used")

                    override fun base(
                        docUuid: UUID,
                        version: Int,
                    ) = error("not used")

                    override fun creditNote(
                        docUuid: UUID,
                        version: Int,
                    ) = error("not used")
                },
            versions =
                object : NetDerivedVersions {
                    override fun build(
                        docUuid: UUID,
                        baseVersion: Int,
                        derived: Derived,
                    ) = error("not used")
                },
            writer = versionWriter,
            factsFor = { _, _ -> error("not used") },
        )
    private val noDeclared =
        object : DeclaredCreditNotes {
            override fun of(
                command: RecordDocumentCommand,
                entityId: UUID,
            ): List<UUID> = emptyList()
        }
    private val noInbound =
        object : InboundEventStore {
            override fun append(
                event: InboundEvent,
                docUuid: UUID,
                version: Int,
            ) {
                appended += docUuid
            }

            override fun findByUuidKey(uuidKey: UuidKey): List<Existing> = error("not used")

            override fun findByFallbackKey(fallbackKey: FallbackKey): List<Existing> = error("not used")

            override fun previousDisposition(docUuid: UUID): BuyerDisposition? = error("not used")
        }

    private val rowWriter = DocumentRowWriter(versionWriter, noRederivation, noDeclared, noInbound)

    private fun version(
        verdict: ScopeVerdict? = ScopeVerdict.IN_SCOPE,
        canonical: String = "R2",
    ) = NewVersion(canonical, verdict, "S-2026.1", "M-3", null, null, date, "user-1")

    private val packs =
        listOf(AppliedPackFact("SCOPE", "gst-scope", "S-2026.1"), AppliedPackFact("MAPPING", "MAP-0042", "M-3"))

    private fun facts(
        verdict: ScopeVerdict? = ScopeVerdict.IN_SCOPE,
        periodRef: String = "2026-Q1",
    ) = DocumentRowFacts(
        uE,
        null,
        380,
        "CTP-118",
        2026,
        null,
        uP,
        DocumentState.INGESTED,
        periodRef,
        packs,
        version(verdict),
    )

    private fun command(
        direction: Direction? = Direction.SALE,
        number: String? = "INV-001",
        path: RoutingNetworkPath = RoutingNetworkPath.NOT_ON_NETWORK,
    ) = RecordDocumentCommand(
        tenantId = t1,
        entityRef = "E1",
        sourceSystem = "S1",
        sourceKey = "K1",
        sourceRevision = 1,
        transactionDate = date,
        direction = direction,
        supplier = PartyIdentifier("UEN", "SUP-1"),
        buyer = PartyIdentifier("UEN", "BUY-1"),
        invoiceBacked = true,
        documentNumber = number,
        networkPath = path,
        documentFunction = DocumentFunction.INVOICE,
    )

    private var innerCalls = 0
    private val versionRequests = mutableListOf<UUID>()
    private val factsRequests = mutableListOf<UUID>()
    private var factsAnswer: (() -> DocumentRowFacts?) = { facts() }

    private fun builder() =
        RowWritingResultBuilder(
            { _, _ ->
                innerCalls++
                calls += "inner"
                "R"
            },
            {
                versionRequests += it
                if (it == d2) 3 else 1
            },
            { _, docUuid, _, _ ->
                factsRequests += docUuid
                factsAnswer()
            },
            rowWriter,
        )

    @Test
    fun `INV-AC-21478 new Doc UUID inserts the row and returns the inner text`() {
        builder().build(command(), d1) shouldBe "R"
        calls shouldBe listOf("inner", "insert", "stage")
        val expected =
            NewDocument(
                d1,
                t1,
                uE,
                null,
                Direction.SALE,
                380,
                "INV-001",
                "CTP-118",
                2026,
                null,
                DocumentState.INGESTED,
                uP,
                version(),
                "E1",
            )
        inserted.single() shouldBe expected
    }

    @Test
    fun `INV-AC-21478 bound Doc UUID creates the next version from version minus one`() {
        builder().build(command(), d2) shouldBe "R"
        versionCalls.single() shouldBe Triple(d2, 2, version())
        inserted shouldBe emptyList()
    }

    @Test
    fun `INV-AC-21478 conflict throws DocumentRowConflict and returns no text`() {
        conflict = true
        assertThrows<DocumentRowConflict> { builder().build(command(), d2) }
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-21478 facts source failure propagates and the store is not called`() {
        factsAnswer = { error("source down") }
        assertThrows<IllegalStateException> { builder().build(command(), d1) }
        calls shouldBe listOf("inner")
    }

    @Test
    fun `INV-AC-21478 absent direction is refused SRT-001 before any call`() {
        assertThrows<RecordRefused> { builder().build(command(direction = null), d1) }.code shouldBe "SRT-001"
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-21478 absent document number is refused SRT-001 before any call`() {
        assertThrows<RecordRefused> { builder().build(command(number = null), d1) }.code shouldBe "SRT-001"
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-23317 C1 a present number is passed to the inserted row unchanged`() {
        builder().build(command(number = "INV-001"), d1)
        innerCalls shouldBe 1
        inserted.single().documentNumber shouldBe "INV-001"
        staged.size shouldBe 1
    }

    @Test
    fun `INV-AC-23317 C2 a null number is refused SRT-001 before any call`() {
        assertRefusedBeforeAnyCall(command(number = null))
    }

    @Test
    fun `INV-AC-23317 C3 an empty number is refused SRT-001 before any call`() {
        assertRefusedBeforeAnyCall(command(number = ""))
    }

    private fun assertRefusedBeforeAnyCall(refusedCommand: RecordDocumentCommand) {
        val refused = assertThrows<RecordRefused> { builder().build(refusedCommand, d1) }
        refused.code shouldBe "SRT-001"
        withClue("inner builder") { innerCalls shouldBe 0 }
        withClue("version source") { versionRequests shouldBe emptyList() }
        withClue("facts source") { factsRequests shouldBe emptyList() }
        withClue("store insert") { inserted shouldBe emptyList() }
        withClue("store createVersion") { versionCalls shouldBe emptyList() }
        withClue("publisher") { staged shouldBe emptyList() }
    }

    @Test
    fun `INV-AC-28091 C5 an absent document function is refused SRT-001 before any call`() {
        val refused = assertThrows<RecordRefused> { builder().build(command().copy(documentFunction = null), d1) }
        refused.code shouldBe "SRT-001"
        calls shouldBe emptyList()
        appended shouldBe emptyList()
    }

    @Test
    fun `INV-AC-21478 null facts write nothing and the inner builder runs once`() {
        factsAnswer = { null }
        builder().build(command(), d1) shouldBe "R"
        calls shouldBe listOf("inner")
        innerCalls shouldBe 1
    }

    @Test
    fun `INV-AC-21478 inner builder runs once and before the store write`() {
        builder().build(command(), d1)
        innerCalls shouldBe 1
        calls.indexOf("inner") shouldBe 0
    }

    @Test
    fun `INV-AC-22904 first version is inserted and announced with the event facts`() {
        rowWriter.write(command(), d1, 1, facts())
        inserted.size shouldBe 1
        val f = staged.single()
        f.docUuid shouldBe d1
        f.entityRef shouldBe "E1"
        f.version shouldBe 1
        f.transactionDate shouldBe date
        f.prescribedPeriodRef shouldBe "2026-Q1"
        f.scopeVerdict shouldBe "IN_SCOPE"
        f.appliedPackVersions shouldBe
            listOf(
                AppliedPackVersion("gst-scope", "S-2026.1", "SCOPE"),
                AppliedPackVersion("MAP-0042", "M-3", "MAPPING"),
            )
        f.traceReference shouldBe "trace/$d1/v1"
        f.canonicalDocument shouldBe "R2"
        f.aggregateId shouldBe null
        f.routingFacts shouldBe RoutingFactsData(RoutingDirection.SALE, RoutingNetworkPath.NOT_ON_NETWORK)
    }

    @Test
    fun `INV-AC-29335 the record path writes the type of each evaluation result, not its identifier`() {
        val evaluated =
            listOf(AppliedPackFact("SCOPE", "gst-scope", "1.0.0"), AppliedPackFact("MAPPING", "gst-mapping", "2.0.0"))
        rowWriter.write(command(), d1, 1, facts().copy(appliedPackVersions = evaluated))
        staged.single().appliedPackVersions shouldBe
            listOf(
                AppliedPackVersion(packIdentifier = "gst-scope", version = "1.0.0", packType = "SCOPE"),
                AppliedPackVersion(packIdentifier = "gst-mapping", version = "2.0.0", packType = "MAPPING"),
            )
    }

    @Test
    fun `INV-AC-22904 next version calls createVersion once and stages version 3`() {
        rowWriter.write(command(), d2, 3, facts())
        versionCalls.single().second shouldBe 2
        val f = staged.single()
        f.version shouldBe 3
        f.traceReference shouldBe "trace/$d2/v3"
        f.routingFacts shouldBe RoutingFactsData(RoutingDirection.SALE, RoutingNetworkPath.NOT_ON_NETWORK)
    }

    @Test
    fun `INV-AC-22904 held facts write the row and stage nothing`() {
        rowWriter.write(command(), d1, 1, facts(verdict = null))
        inserted.size shouldBe 1
        staged shouldBe emptyList()
        rowWriter.write(command(), d2, 3, facts(verdict = null))
        versionCalls.size shouldBe 1
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-22904 period unassigned facts write the row and stage nothing`() {
        rowWriter.write(command(), d1, 1, facts(periodRef = ""))
        inserted.size shouldBe 1
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-22904 conflict throws DocumentRowConflict and stages nothing`() {
        conflict = true
        assertThrows<DocumentRowConflict> { rowWriter.write(command(), d2, 3, facts()) }
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-22904 networkPath is copied from the command`() {
        rowWriter.write(command(path = RoutingNetworkPath.RELAY_ISSUANCE), d1, 1, facts())
        val r = staged.single().routingFacts
        r.direction shouldBe RoutingDirection.SALE
        r.networkPath shouldBe RoutingNetworkPath.RELAY_ISSUANCE
        r.counterpartyOnNetwork shouldBe null
        r.debitNote shouldBe null
        r.selfBillingAssignment shouldBe null
    }

    @Test
    fun `INV-AC-29286 a recorded debit note is announced with debitNote true`() {
        rowWriter.write(command().copy(documentFunction = DocumentFunction.DEBIT_NOTE), d1, 1, facts())
        staged.single().routingFacts shouldBe
            RoutingFactsData(RoutingDirection.SALE, RoutingNetworkPath.NOT_ON_NETWORK, debitNote = true)
    }

    @Test
    fun `INV-AC-29286 every other document function is announced with no debitNote`() {
        val others = DocumentFunction.entries - DocumentFunction.DEBIT_NOTE
        others.forEach { rowWriter.write(command().copy(documentFunction = it), d1, 1, facts()) }
        staged.size shouldBe others.size
        others.zip(staged).forEach { (function, announced) ->
            withClue(function) {
                announced.routingFacts shouldBe
                    RoutingFactsData(RoutingDirection.SALE, RoutingNetworkPath.NOT_ON_NETWORK)
            }
        }
    }

    @Test
    fun `INV-AC-29288 every pair of the facts is announced by exact name, whatever the command direction`() {
        val pairs =
            RoutingDirection.entries.flatMap { d -> SelfBillingSubmissionType.entries.map { d to it } }
        listOf(Direction.SALE, Direction.PURCHASE).forEach { commandDirection ->
            pairs.forEach { (direction, type) ->
                staged.clear()
                val pair = SelfBillingPairFact(direction.name, type.name)
                rowWriter.write(command(commandDirection), d1, 1, facts().copy(selfBillingAssignment = pair))
                withClue(commandDirection to pair) {
                    staged.single().routingFacts shouldBe
                        RoutingFactsData(
                            RoutingDirection.valueOf(commandDirection.name),
                            RoutingNetworkPath.NOT_ON_NETWORK,
                            selfBillingAssignment = SelfBillingAssignmentData(direction, type),
                        )
                }
            }
        }
    }

    @Test
    fun `INV-AC-29288 a next version announces the pair of its facts`() {
        val pair = SelfBillingPairFact("PURCHASE", "TYPE_3")
        rowWriter.write(command(), d2, 3, facts().copy(selfBillingAssignment = pair))
        staged.single().routingFacts.selfBillingAssignment shouldBe
            SelfBillingAssignmentData(RoutingDirection.PURCHASE, SelfBillingSubmissionType.TYPE_3)
    }

    @Test
    fun `INV-AC-29288 facts without a pair announce no assignment, also for a self-billed type code`() {
        listOf(Direction.SALE, Direction.PURCHASE).forEach {
            rowWriter.write(command(it), d1, 1, facts().copy(documentTypeCode = 389))
        }
        staged.map { it.routingFacts.selfBillingAssignment } shouldBe listOf(null, null)
    }

    @Test
    fun `INV-AC-29288 an unknown enum text throws and nothing is announced without the assignment`() {
        listOf(
            SelfBillingPairFact("sale", "TYPE_2"),
            SelfBillingPairFact("SUPPLY", "TYPE_2"),
            SelfBillingPairFact("SALE", "TYPE_4"),
            SelfBillingPairFact("SALE", "type_2"),
            SelfBillingPairFact("SALE", ""),
        ).forEach {
            withClue(it) {
                assertThrows<IllegalArgumentException> {
                    rowWriter.write(command(), d1, 1, facts().copy(selfBillingAssignment = it))
                }
            }
        }
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29290 the on-network value of the facts is announced unchanged, absent stays absent`() {
        listOf(true, false, null).forEach { onNetwork ->
            RoutingNetworkPath.entries.filter { it != RoutingNetworkPath.RECEIVED_VIA_NETWORK }.forEach { path ->
                staged.clear()
                rowWriter.write(command(path = path), d1, 1, facts().copy(counterpartyOnNetwork = onNetwork))
                withClue(onNetwork to path) {
                    staged.single().routingFacts shouldBe
                        RoutingFactsData(RoutingDirection.SALE, path, counterpartyOnNetwork = onNetwork)
                }
            }
        }
    }

    @Test
    fun `INV-AC-29290 a next version announces the on-network value of its own facts`() {
        listOf(true, false, null).forEach { onNetwork ->
            staged.clear()
            rowWriter.write(command(), d2, 3, facts().copy(counterpartyOnNetwork = onNetwork))
            withClue(onNetwork) { staged.single().routingFacts.counterpartyOnNetwork shouldBe onNetwork }
        }
    }

    @Test
    fun `INV-AC-22904 no constructor parameter of DocumentRowWriter is a DocumentStore`() {
        DocumentRowWriter::class.java.constructors
            .flatMap { it.parameterTypes.toList() }
            .none { DocumentStore::class.java.isAssignableFrom(it) } shouldBe true
    }
}
