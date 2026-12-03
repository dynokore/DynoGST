package com.dynokore.gst.reconciliation.acceptance

import com.dynokore.gst.reconciliation.adapters.http.BackfillController
import com.dynokore.gst.reconciliation.adapters.http.IntraTenantViewController
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationController
import com.dynokore.gst.reconciliation.adapters.http.ReturnsController
import com.dynokore.gst.reconciliation.adapters.http.RunsController
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File

class OperationsGateTest {
    private val contractDir = File(System.getProperty("gst.contract.dir"))
    private val openapi = File(contractDir, "openapi.yaml").readText()
    private val asyncapi = File(contractDir, "asyncapi.yaml").readText()
    private val doneText = File(System.getProperty("gst.root.dir"), "done-tasks.txt").takeIf { it.isFile }?.readText()
    private val tsv = File(System.getProperty("gst.root.dir"), "operations.tsv").readText()

    /** Operations answering 501 (OperationsStubs): what each controller method does for placeholder arguments. */
    private val stubs: Set<String> =
        OperationsStubs.stubs(
            listOf(
                ReturnsController::class.java,
                ReconciliationController::class.java,
                RunsController::class.java,
                IntraTenantViewController::class.java,
                BackfillController::class.java,
            ),
        )

    /** A synthetic stub set for the probes: every real operation is implemented, the gate logic is still probed. */
    private val probeStubs = setOf("exportWorkPaper")

    private fun run(
        table: String = tsv,
        spec: String = openapi,
        done: String? = "",
        stubSet: Set<String> = stubs,
    ) = OperationsGate.findings(table, spec, asyncapi, stubSet, done)

    @Test
    fun `the real table covers the real contract`() {
        OperationsGate.contractOperations(openapi).size shouldBe 11
        OperationsGate.contractChannels(asyncapi).size shouldBe 3
        run(done = doneText).shouldBeEmpty()
        doneText shouldBe "INV-T-24486\nINV-T-28557\nINV-T-29936\n"
    }

    @Test
    fun `every operation of the real contract is a stub until a task overrides it`() {
        // uploadGstReturn: INV-T-24367; listRuns, getRun: INV-T-24376; getReconciliation: INV-T-24421;
        // getWorkPaper, annotateVariance: INV-T-24380; attestWorkPaper: INV-T-24459;
        // exportWorkPaper: INV-T-24486; listIntraTenantPairs: INV-T-28557;
        // viewIntraTenantPairs: INV-T-29936. None is a stub.
        stubs shouldBe
            OperationsGate.contractOperations(openapi) -
            setOf(
                "uploadGstReturn",
                "listRuns",
                "getRun",
                "getReconciliation",
                "getWorkPaper",
                "annotateVariance",
                "attestWorkPaper",
                "exportWorkPaper",
                "listIntraTenantPairs",
                "viewIntraTenantPairs",
            )
    }

    @Test
    @DisplayName(
        "INV-AC-27705 the pinned contract holds projectBackfillEffect once with the tag backfill " +
            "and it is an UNASSIGNED stub or served by INV-T-27708",
    )
    fun backfillEffectStubOrServed() {
        val operations = operationsWithId("projectBackfillEffect")
        operations.size shouldBe 1
        operations.single()["tags"] shouldBe listOf("backfill")

        val rows = tsv.lines().filter { it.split('\t').getOrNull(1) == "projectBackfillEffect" }
        rows.size shouldBe 1
        listOf(
            "operation\tprojectBackfillEffect\tUNASSIGNED" to true,
            "operation\tprojectBackfillEffect\tINV-T-27708" to false,
        ) shouldContain (rows.single() to ("projectBackfillEffect" in stubs))
    }

    /** Every operation of the pinned contract whose operationId equals [operationId], one entry per path and method. */
    private fun operationsWithId(operationId: String): List<Map<*, *>> {
        val document = Yaml().load<Map<String, Any>>(openapi)
        return (document.getValue("paths") as Map<*, *>)
            .values
            .flatMap { (it as Map<*, *>).values }
            .filterIsInstance<Map<*, *>>()
            .filter { it["operationId"] == operationId }
    }

    @Test
    fun `an operation added to a copy of the contract is missing from the table`() {
        val extra =
            openapi.replaceFirst(
                "paths:",
                "paths:\n  /v1/probe:\n    get:\n      operationId: probeOperation\n" +
                    "      responses:\n        '200':\n          description: ok",
            )
        run(spec = extra) shouldContain "operation probeOperation: in the contract, missing from operations.tsv"
    }

    @Test
    fun `a lower case unassigned and TBD fail`() {
        run(table = tsv.replaceFirst("UNASSIGNED", "unassigned")).shouldNotBeEmpty()
        run(table = tsv.replaceFirst("UNASSIGNED", "TBD")).shouldNotBeEmpty()
        run(table = tsv.replaceFirst("UNASSIGNED", "INV-T-12x")).shouldNotBeEmpty()
        run(table = tsv.replaceFirst("UNASSIGNED", "")).shouldNotBeEmpty()
    }

    @Test
    fun `a listed operation marked done with a 501 stub fails`() {
        val table = tsv.replaceFirst("exportWorkPaper\tINV-T-24486", "exportWorkPaper\tINV-T-9999")
        run(table = table, stubSet = probeStubs).shouldBeEmpty()
        run(table = table, done = "INV-T-9999\n", stubSet = probeStubs) shouldContain
            "operation exportWorkPaper: task INV-T-9999 is done but the operation still answers 501"
        run(table = table, done = "INV-T-9999\n", stubSet = probeStubs - "exportWorkPaper").shouldBeEmpty()
    }

    @Test
    fun `a channel missing from the table, a duplicate row and an unknown row fail`() {
        run(table = tsv.lines().filterNot { it.contains("example-happened") }.joinToString("\n")).shouldNotBeEmpty()
        run(table = tsv.trimEnd() + "\noperation\tgetWorkPaper\tUNASSIGNED\n").shouldNotBeEmpty()
        run(table = tsv.trimEnd() + "\noperation\tnoSuchOperation\tUNASSIGNED\n").shouldNotBeEmpty()
        run(table = tsv.trimEnd() + "\nqueue\tx\tUNASSIGNED\n").shouldNotBeEmpty()
    }

    @Test
    fun `the done set fails on a missing file, a non key line and a key naming no row`() {
        run(done = null) shouldContain "done-tasks.txt: the file is missing"
        run(done = "TBD\n") shouldContain "done-tasks.txt: 'TBD' is not exactly an INV-T key"
        run(done = "inv-t-5964\n") shouldContain "done-tasks.txt: 'inv-t-5964' is not exactly an INV-T key"
        val table = tsv.replaceFirst("exportWorkPaper\tINV-T-24486", "exportWorkPaper\tINV-T-5970")
        run(table = table, done = "INV-T-59700\n") shouldContain
            "done-tasks.txt: INV-T-59700 names no row of operations.tsv"
        run(table = table, done = "INV-T-5970 \n").shouldNotBeEmpty()
    }

    @Test
    fun `a listed key whose operation is implemented passes`() {
        val table = tsv.replaceFirst("exportWorkPaper\tINV-T-24486", "exportWorkPaper\tINV-T-5970")
        run(table = table, done = "INV-T-5970\n", stubSet = probeStubs - "exportWorkPaper").shouldBeEmpty()
    }
}
