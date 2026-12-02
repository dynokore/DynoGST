package com.dynokore.gst.masterdata.application.imports

import com.dynokore.gst.masterdata.application.counterparty.MasterDataResolvedPublisher
import com.dynokore.gst.masterdata.application.gapreport.RecordState
import com.dynokore.gst.masterdata.application.held.HeldDocumentFact
import com.dynokore.gst.masterdata.application.held.HeldDocuments
import com.dynokore.gst.masterdata.application.rate.ApprovedRateSources
import com.dynokore.gst.masterdata.application.rate.ElectedRate
import com.dynokore.gst.masterdata.application.rate.ElectedRateSource
import com.dynokore.gst.masterdata.application.rate.FakeRateImportStore
import com.dynokore.gst.masterdata.application.rate.ImportRates
import com.dynokore.gst.masterdata.application.rate.ImportRatesCommand
import com.dynokore.gst.masterdata.application.rate.ImportRatesOutcome
import com.dynokore.gst.masterdata.application.rate.RateRow
import com.dynokore.gst.masterdata.application.rate.RateStore
import com.dynokore.gst.masterdata.application.rate.SaveResult
import com.dynokore.gst.masterdata.application.rate.directRunner
import com.dynokore.gst.masterdata.application.request.FakeParties
import com.dynokore.gst.masterdata.domain.counterparty.CounterpartyVersion
import com.dynokore.gst.masterdata.domain.counterparty.ImportAnalysis
import com.dynokore.gst.masterdata.domain.counterparty.ImportRow
import com.dynokore.gst.masterdata.domain.counterparty.PartyRef
import com.dynokore.gst.masterdata.domain.counterparty.RejectedImportRow
import com.dynokore.gst.masterdata.domain.rate.ExchangeRate
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** One shared trace: every fake logs into it, so the order inside and around the transaction is observable. */
private class Trace {
    val log = mutableListOf<String>()
    var depth = 0
    val tx =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T {
                depth++
                try {
                    val out = block()
                    log += "commit"
                    return out
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Throwable,
                ) {
                    log += "rollback"
                    throw e
                } finally {
                    depth--
                }
            }
        }
}

private class StepBoom : RuntimeException("the recording step failed")

class ImportRecordingStepTest {
    private val trace = Trace()
    private val clock = Clock.fixed(Instant.parse("2026-11-09T01:00:00Z"), ZoneOffset.UTC)

    // ---- rates ----
    private val day = LocalDate.parse("2026-11-03")
    private val saved = mutableListOf<ExchangeRate>()
    private var failSave = false
    private val rateStore =
        object : RateStore {
            override fun latest(
                source: String,
                baseCurrency: String,
                quoteCurrency: String,
                date: LocalDate,
            ) = null

            override fun history(
                source: String,
                baseCurrency: String,
                quoteCurrency: String,
                date: LocalDate,
            ) = emptyList<ExchangeRate>()

            override fun inForce(
                source: String,
                baseCurrency: String,
                quoteCurrency: String,
                onDate: LocalDate,
            ) = null

            override fun save(rate: ExchangeRate): SaveResult {
                check(!failSave) { "the load fails" }
                trace.log += "save"
                saved += rate
                return SaveResult.Saved
            }
        }
    private val rateRecords =
        object : com.dynokore.gst.masterdata.application.rate.RateImportStore {
            private val inner = FakeRateImportStore()
            val state get() = inner.records["IMP-1"]?.state

            override fun insertRunning(
                importId: String,
                entity: String,
                actor: String,
                source: String,
                rangeFrom: LocalDate,
                rangeTo: LocalDate,
            ) = inner.insertRunning(importId, entity, actor, source, rangeFrom, rangeTo)

            override fun finish(
                importId: String,
                completedAt: Instant,
                appliedCount: Int,
                failedCount: Int,
                rejectedRows: List<com.dynokore.gst.masterdata.application.rate.RejectedRateRow>,
            ) {
                trace.log += "finish"
                inner.finish(importId, completedAt, appliedCount, failedCount, rejectedRows)
            }

            override fun fail(importId: String) = inner.fail(importId)

            override fun find(importId: String) = inner.find(importId)

            override fun failRunningBefore(before: Instant) = 0
        }
    private var electedSource: String? = "MAS"

    private fun rates() =
        ImportRates(
            trace.tx,
            rateStore,
            ElectedRateSource { _, _ -> electedSource?.let { ElectedRate(it, "SPOT") } },
            ApprovedRateSources { _, _, _ -> true },
            { trace.log += "publish" },
            rateRecords,
            clock,
            directRunner(),
        )

    private fun rateRow(
        n: Int,
        base: String,
        rate: String,
    ) = RateRow(n, base, "SGD", day, rate)

    private fun rateCmd(rows: List<RateRow>) =
        ImportRatesCommand("E1", "IDN-0001", "MAS", day, day, "IMP-1", "h", rows.size, rows)

    private class Seen<T> {
        val calls = mutableListOf<List<T>>()
        val insideTx = mutableListOf<Boolean>()
        val ids = mutableListOf<String>()
    }

    private fun <T> Seen<T>.step(): (List<T>) -> Unit =
        { stored ->
            calls += stored
            insideTx += trace.depth > 0
            trace.log += "recording"
        }

    private fun Seen<CounterpartyVersion>.cpStep(): (String, List<CounterpartyVersion>) -> Unit =
        { importId, stored ->
            ids += importId
            step()(stored)
        }

    @Test
    fun `INV-AC-30521 rates the step runs once, inside the load transaction, last, with the stored rates`() {
        val seen = Seen<ExchangeRate>()
        val rows = listOf(rateRow(1, "USD", "1.35"), rateRow(2, "EUR", "1.5"))
        assertInstanceOf(ImportRatesOutcome.Loaded::class.java, rates().handle(rateCmd(rows), seen.step()))
        assertEquals(1, seen.calls.size)
        assertEquals(listOf(true), seen.insideTx)
        assertEquals(saved, seen.calls.single())
        assertEquals(listOf("USD", "EUR"), seen.calls.single().map { it.baseCurrency })
        val tail = trace.log.dropWhile { it != "finish" }
        assertEquals(listOf("finish", "publish", "recording", "commit"), tail.take(4))
        assertEquals(RecordState.SUCCEEDED, rateRecords.state)
    }

    @Test
    fun `INV-AC-30521 rates the step receives the stored rates, not the rows of the file`() {
        val seen = Seen<ExchangeRate>()
        val rows = listOf(rateRow(1, "USD", "1.35"), rateRow(2, "EUR", "abc"), rateRow(3, "JPY", "-1"))
        rates().handle(rateCmd(rows), seen.step())
        assertEquals(listOf("USD"), seen.calls.single().map { it.baseCurrency })
    }

    @Test
    fun `INV-AC-30521 rates a load that stored nothing still calls the step once with an empty list`() {
        val seen = Seen<ExchangeRate>()
        rates().handle(rateCmd(listOf(rateRow(1, "USD", "abc"))), seen.step())
        assertEquals(listOf(emptyList<ExchangeRate>()), seen.calls)
    }

    @Test
    fun `INV-AC-30521 rates a refused call does not call the step`() {
        val seen = Seen<ExchangeRate>()
        electedSource = null
        val out = rates().handle(rateCmd(listOf(rateRow(1, "USD", "1.35"))), seen.step())
        assertEquals(ImportRatesOutcome.SourceNotElected, out)
        assertTrue(seen.calls.isEmpty())
    }

    @Test
    fun `INV-AC-30521 rates a load that throws does not call the step and the record is failed`() {
        val seen = Seen<ExchangeRate>()
        failSave = true
        assertThrows<IllegalStateException> { rates().handle(rateCmd(listOf(rateRow(1, "USD", "1.35"))), seen.step()) }
        assertTrue(seen.calls.isEmpty())
        assertEquals(RecordState.FAILED, rateRecords.state)
    }

    @Test
    fun `INV-AC-30521 rates a throw of the step fails the load, rolls the transaction back and fails the record`() {
        val seen = Seen<ExchangeRate>()
        val boom: (List<ExchangeRate>) -> Unit = {
            seen.calls += it
            throw StepBoom()
        }
        assertThrows<StepBoom> { rates().handle(rateCmd(listOf(rateRow(1, "USD", "1.35"))), boom) }
        assertEquals(1, seen.calls.size)
        assertEquals(RecordState.FAILED, rateRecords.state)
        val afterFinish = trace.log.dropWhile { it != "finish" }
        // INV-T-30530: the event is appended inside the load transaction, so the rollback takes it back
        assertEquals(listOf("finish", "publish", "rollback"), afterFinish.take(3))
    }

    // ---- counterparties ----
    private val parties = FakeParties()
    private val dryRunRows =
        listOf(
            ImportRow("C1", "53012345X", "One", "1 Road", "123456"),
            ImportRow("C2", "53012346K", "Two", "2 Road", "123457"),
        )
    private val dryRun =
        DryRunRecord(
            "DRY-1",
            "IDN-0001",
            "hash",
            2,
            dryRunRows,
            RecordState.SUCCEEDED,
            Instant.EPOCH,
            Instant.EPOCH,
            null,
            null,
        )
    private var dryRunState = RecordState.SUCCEEDED
    private var failAppend = false
    private val importRecords = linkedMapOf<String, ImportRecordData>()
    private val dryRuns =
        object : DryRunStore {
            override fun insertRunning(
                dryRunId: String,
                actor: String,
                fileHash: String,
                rows: List<ImportRow>,
            ) = dryRun

            override fun finish(
                dryRunId: String,
                analysis: ImportAnalysis,
            ) = Unit

            override fun fail(dryRunId: String) = Unit

            override fun find(dryRunId: String) = dryRun.copy(state = dryRunState).takeIf { dryRunId == "DRY-1" }

            override fun failRunningBefore(before: Instant) = 0
        }
    private val importStore =
        object : ImportStore {
            override fun insertRunning(
                importId: String,
                entity: String,
                actor: String,
                dryRunId: String,
                fileHash: String,
                providedBy: ImportProvenance,
            ) = ImportRecordData(
                importId,
                entity,
                actor,
                dryRunId,
                fileHash,
                providedBy,
                RecordState.RUNNING,
                Instant.EPOCH,
                null,
                null,
                null,
                null,
                null,
                null,
            ).also { importRecords[importId] = it }

            override fun finish(
                importId: String,
                completedAt: Instant,
                appliedCount: Int,
                failedCount: Int,
                rejectedRows: List<RejectedImportRow>,
                recordHash: String,
            ) {
                trace.log += "finish"
                importRecords[importId] =
                    importRecords.getValue(importId).copy(
                        state = RecordState.SUCCEEDED,
                        completedAt = completedAt,
                        appliedCount = appliedCount,
                        failedCount = failedCount,
                        rejectedRows = rejectedRows,
                        recordHash = recordHash,
                    )
            }

            override fun fail(importId: String) {
                importRecords[importId] = importRecords.getValue(importId).copy(state = RecordState.FAILED)
            }

            override fun find(importId: String) = importRecords[importId]

            override fun findByDryRun(dryRunId: String) = importRecords.values.firstOrNull { it.dryRunId == dryRunId }

            override fun failRunningBefore(before: Instant) = 0
        }
    private val failingParties =
        object : com.dynokore.gst.masterdata.application.counterparty.CounterpartyRepository by parties {
            override fun append(
                party: PartyRef,
                content: com.dynokore.gst.masterdata.domain.counterparty.CounterpartyContent,
                recordedAt: Instant,
                importId: String?,
            ): CounterpartyVersion {
                check(!failAppend) { "the apply fails" }
                trace.log += "append"
                return parties.append(party, content, recordedAt, importId)
            }
        }

    private fun counterparties() =
        ImportCounterparties(
            trace.tx,
            failingParties,
            dryRuns,
            importStore,
            clock,
            object : MasterDataResolvedPublisher {
                override fun publish(
                    entity: String,
                    version: CounterpartyVersion,
                    docUuids: List<UUID>,
                ) {
                    trace.log += "publish"
                }

                override fun publish(
                    entity: String,
                    version: CounterpartyVersion,
                ) = publish(entity, version, emptyList())
            },
            object : HeldDocuments {
                override fun apply(fact: HeldDocumentFact) = Unit

                override fun heldFor(
                    entity: String,
                    party: PartyRef,
                ) = emptyList<UUID>()

                override fun rul011Blocked(entity: String) = emptySet<PartyRef>()
            },
            { _, _, _ ->
                trace.log += "evidence"
            },
            directRunner(),
        )

    private val command = ImportCommand("E1", "IDN-0001", "DRY-1", "hash", ImportProvenance.MIGRATED)

    @Test
    fun `INV-AC-30521 counterparties the step runs once, in the apply transaction, last, with the appended`() {
        val seen = Seen<CounterpartyVersion>()
        val run = counterparties().handle(command, seen.cpStep())
        assertEquals(1, seen.calls.size)
        assertEquals(listOf(true), seen.insideTx)
        assertEquals(parties.versions.toList(), seen.calls.single())
        assertEquals(2, seen.calls.single().size)
        val tail = trace.log.dropWhile { it != "finish" }
        assertEquals(listOf("finish", "evidence", "recording", "commit"), tail.take(4))
        assertEquals(RecordState.SUCCEEDED, run.record.state)
    }

    @Test
    fun `INV-AC-30521 counterparties a load that wrote nothing still calls the step once with an empty list`() {
        val seen = Seen<CounterpartyVersion>()
        dryRunState = RecordState.SUCCEEDED
        val empty = counterpartiesWithRows(emptyList())
        empty.handle(command, seen.cpStep())
        assertEquals(listOf(emptyList<CounterpartyVersion>()), seen.calls)
    }

    private fun counterpartiesWithRows(rows: List<ImportRow>): ImportCounterparties {
        val emptyRuns =
            object : DryRunStore by dryRuns {
                override fun find(dryRunId: String) = dryRun.copy(rows = rows)
            }
        return ImportCounterparties(
            trace.tx,
            failingParties,
            emptyRuns,
            importStore,
            clock,
            object : MasterDataResolvedPublisher {
                override fun publish(
                    entity: String,
                    version: CounterpartyVersion,
                    docUuids: List<UUID>,
                ) = Unit

                override fun publish(
                    entity: String,
                    version: CounterpartyVersion,
                ) = Unit
            },
            object : HeldDocuments {
                override fun apply(fact: HeldDocumentFact) = Unit

                override fun heldFor(
                    entity: String,
                    party: PartyRef,
                ) = emptyList<UUID>()

                override fun rul011Blocked(entity: String) = emptySet<PartyRef>()
            },
            { _, _, _ -> },
            directRunner(),
        )
    }

    @Test
    fun `INV-AC-30521 counterparties a refused call does not call the step`() {
        val seen = Seen<CounterpartyVersion>()
        dryRunState = RecordState.FAILED
        assertThrows<ImportDryRunRefused> { counterparties().handle(command, seen.cpStep()) }
        assertTrue(seen.calls.isEmpty())
    }

    @Test
    fun `INV-AC-30521 counterparties a load that throws does not call the step and the record is failed`() {
        val seen = Seen<CounterpartyVersion>()
        failAppend = true
        assertThrows<IllegalStateException> { counterparties().handle(command, seen.cpStep()) }
        assertTrue(seen.calls.isEmpty())
        assertEquals(RecordState.FAILED, importRecords.values.single().state)
    }

    @Test
    fun `INV-AC-30521 counterparties a throw of the step fails the apply, rolls back and fails the record`() {
        val seen = Seen<CounterpartyVersion>()
        val boom: (String, List<CounterpartyVersion>) -> Unit = { _, appended ->
            seen.calls += appended
            throw StepBoom()
        }
        assertThrows<StepBoom> { counterparties().handle(command, boom) }
        assertEquals(1, seen.calls.size)
        assertEquals(RecordState.FAILED, importRecords.values.single().state)
        assertEquals(listOf("evidence", "rollback"), trace.log.dropWhile { it != "evidence" }.take(2))
    }

    @Test
    fun `INV-AC-30521 counterparties a repeat answers repeat true without the step, a first call false`() {
        val seen = Seen<CounterpartyVersion>()
        val importer = counterparties()
        val first = importer.handle(command, seen.cpStep())
        assertFalse(first.repeat)
        assertEquals(1, seen.calls.size)
        val appended = parties.versions.size
        val again = importer.handle(command, seen.cpStep())
        assertTrue(again.repeat)
        assertEquals(first.record.importId, again.record.importId)
        assertEquals(1, seen.calls.size, "the repeat calls no step")
        assertEquals(appended, parties.versions.size, "the repeat writes nothing")
    }

    @Test
    fun `INV-AC-31752 counterparties the step receives the started record import id with versions appended`() {
        val seen = Seen<CounterpartyVersion>()
        val run = counterparties().handle(command, seen.cpStep())
        assertEquals(2, seen.calls.single().size)
        assertEquals(listOf(run.record.importId), seen.ids)
        assertEquals(importRecords.keys.toList(), seen.ids)
    }

    @Test
    fun `INV-AC-31752 counterparties the step receives the import id where the apply appended none`() {
        val seen = Seen<CounterpartyVersion>()
        val run = counterpartiesWithRows(emptyList()).handle(command, seen.cpStep())
        assertEquals(listOf(emptyList<CounterpartyVersion>()), seen.calls)
        assertEquals(listOf(run.record.importId), seen.ids)
        assertEquals(importRecords.keys.toList(), seen.ids)
    }

    @Test
    fun `INV-AC-31752 counterparties the step is called for a first call only, once, and not for a repeat`() {
        val seen = Seen<CounterpartyVersion>()
        val importer = counterparties()
        val first = importer.handle(command, seen.cpStep())
        importer.handle(command, seen.cpStep())
        assertEquals(listOf(first.record.importId), seen.ids)
    }
}
