package com.dynokore.gst.payload.application.build

import com.dynokore.gst.payload.application.payload.PayloadReadyFacts
import com.dynokore.gst.payload.application.payload.PublishPayloadReady
import com.dynokore.gst.payload.application.payload.RegenerationFacts
import com.dynokore.gst.payload.domain.ClassifiedFinding
import com.dynokore.gst.payload.domain.LayerOneSeverity
import com.dynokore.gst.payload.domain.PayloadSizeCheck
import com.dynokore.gst.payload.domain.SpecificationFamily
import com.dynokore.gst.payload.domain.ValidationVerdict
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

/**
 * The stored canonical input of a version; the last five members are null when the events carried none: the
 * [connectionRef] of the type decision and the [transactionDate] of the canonical version are never defaulted.
 */
data class BuildInput(
    val entityRef: String,
    val canonicalDocument: String,
    val aggregateId: String?,
    val direction: String?,
    val counterpartyOnNetwork: Boolean?,
    val connectionRef: String? = null,
    val transactionDate: LocalDate? = null,
) {
    /** The one request both family reads of a build send (projector and publish). */
    fun familyRequest(): FamilyRequest = FamilyRequest(entityRef, connectionRef, transactionDate)
}

/** What the family source needs: the entity, its connection and the document date the family is read at. */
data class FamilyRequest(
    val entityRef: String,
    val connectionRef: String?,
    val on: LocalDate?,
)

/** The result of projecting a canonical document: the payload bytes, or a blocking validation trace. */
sealed interface Projection {
    /**
     * [packIdentifier] and [packVersion] name the one MDE pack read of the projection, both null or both set;
     * [packContents] is the contents text of that read, null when none is named.
     */
    class Built(
        val bytes: ByteArray,
        val packVersion: String? = null,
        val packContents: String? = null,
        val packIdentifier: String? = null,
    ) : Projection {
        init {
            require((packIdentifier == null) == (packVersion == null)) {
                "packIdentifier and packVersion must be both set or both null"
            }
        }
    }

    /** [packVersion] is the version of the active MDE pack the projection read; null when it read none. */
    data class Blocked(
        val validationTrace: String,
        val packVersion: String? = null,
    ) : Projection
}

/** One pack of the `packVersions` of a `PayloadRejected` event: the [packType] and the [version] built from. */
data class PackVersionFact(
    val packType: String,
    val version: String,
)

/**
 * The facts of one `PayloadRejected` event: a catalogue [code] (PAY-010) or the opaque [validationTrace]. [packVersions]
 * is null when no pack was read.
 */
data class PayloadRejectedFacts(
    val entityRef: String,
    val docUuid: UUID,
    val version: Int,
    val code: String?,
    val validationTrace: String?,
    val packVersions: List<PackVersionFact>? = null,
    val decisions: List<RejectionDecision>? = null,
    val releaseRefusal: NoAcceptedReleaseFacts? = null,
)

/**
 * One decision entry of the optional `decisions` member of `PayloadRejected`. The bounds are those of the payload
 * contract; an entry that breaks one is refused when it is built. [inputs] may be empty (the contract states no
 * minimum).
 */
data class RejectionDecision(
    val code: String,
    val ruleId: String,
    val packVersions: List<DecisionPackVersion>,
    val inputs: List<DecisionInputFact>,
    val assertionText: String? = null,
) {
    init {
        require(CODE_PATTERN.matches(code)) { "decision code must match ^[A-Z]{3}-[0-9]{3}\$" }
        require(ruleId.length in 1..RULE_ID_MAX) { "decision ruleId must be 1 to $RULE_ID_MAX characters" }
        require(packVersions.isNotEmpty()) { "decision packVersions must not be empty" }
        require(assertionText == null || assertionText.length in 1..ASSERTION_MAX) {
            "decision assertionText must be 1 to $ASSERTION_MAX characters"
        }
    }

    companion object {
        private val CODE_PATTERN = Regex("^[A-Z]{3}-[0-9]{3}$")
        const val RULE_ID_MAX = 80
        const val ASSERTION_MAX = 500
    }
}

/** The pack identifier and version a decision was taken under. */
data class DecisionPackVersion(
    val packIdentifier: String,
    val version: String,
)

/** One input of a decision; [value] is at most 500 characters. */
data class DecisionInputFact(
    val name: String,
    val value: String,
    val businessTermId: String? = null,
) {
    init {
        require(name.length in 1..NAME_MAX) { "decision input name must be 1 to $NAME_MAX characters" }
        require(value.length <= VALUE_MAX) { "decision input value must be at most $VALUE_MAX characters" }
    }

    companion object {
        const val NAME_MAX = 100
        const val VALUE_MAX = 500
    }
}

/** Stages a `PayloadRejected` event for release in the caller's transaction. */
fun interface PayloadRejectedPublisher {
    fun stage(facts: PayloadRejectedFacts)
}

fun interface BuildInputsReader {
    fun read(
        docUuid: UUID,
        version: Int,
    ): BuildInput?
}

fun interface TypeDecisionReader {
    /** TYPE_1A, TYPE_1B, TYPE_2 or TYPE_3; null when submission-svc has not decided. */
    fun typeOf(
        docUuid: UUID,
        version: Int,
    ): String?
}

fun interface PayloadProjector {
    fun project(
        input: BuildInput,
        submissionType: String,
    ): Projection
}

fun interface SpecificationFamilySource {
    fun familyOf(request: FamilyRequest): String
}

fun interface BuildOutcomes {
    /** True exactly once per (docUuid, version): records that the version is being built. */
    fun firstTime(
        docUuid: UUID,
        version: Int,
    ): Boolean
}

/** The result of the layer-one check: the classified findings, the decision entries and the packs it ran under. */
data class LayerOneResult(
    val findings: List<ClassifiedFinding>,
    val decisions: List<RejectionDecision>,
    val packVersions: List<PackVersionFact>,
)

/** Runs layer one (the Schematron pack) on the built [bytes] of the given [specificationVersion]. */
fun interface LayerOneCheck {
    fun check(
        bytes: ByteArray,
        specificationVersion: String,
    ): LayerOneResult
}

/** The check of a service without a layer-one adapter: no finding, no decision, no pack. */
val NOT_WIRED: LayerOneCheck = LayerOneCheck { _, _ -> LayerOneResult(emptyList(), emptyList(), emptyList()) }

/** The input or the type decision is not stored yet; the job is retried and nothing is staged. */
class BuildNotReady(
    message: String,
) : RuntimeException(message)

/** The submission types of model/architecture/submission-types.yaml: decision spelling and PayloadReady spelling. */
enum class SubmissionType(
    val decision: String,
    val payloadSpelling: String,
) {
    TYPE_1A("TYPE_1A", "1A"),
    TYPE_1B("TYPE_1B", "1B"),
    TYPE_2("TYPE_2", "2"),
    TYPE_3("TYPE_3", "3"),
    ;

    companion object {
        fun fromDecision(text: String): SubmissionType =
            entries.firstOrNull { it.decision == text } ?: error("unknown submission type: $text")
    }
}

/**
 * Builds the payload of one version and stages `PayloadReady` or `PayloadRejected`. It opens no transaction: the
 * claimed job runs it in one.
 */
@Suppress("LongParameterList") // the ten ports of the build
class BuildPayload(
    private val inputs: BuildInputsReader,
    private val decisions: TypeDecisionReader,
    private val projector: PayloadProjector,
    private val families: SpecificationFamilySource,
    private val ready: PublishPayloadReady,
    private val rejected: PayloadRejectedPublisher,
    private val outcomes: BuildOutcomes,
    private val layerOne: LayerOneCheck,
    private val releases: SpecificationReleaseSelector,
    private val layerTwo: MdeLayerTwoCheck,
    private val recorder: BuiltPayloadRecorder,
) {
    fun run(
        docUuid: UUID,
        version: Int,
    ) {
        val input = inputs.read(docUuid, version) ?: throw BuildNotReady("no canonical input for $docUuid:$version")
        val decision =
            decisions.typeOf(docUuid, version) ?: throw BuildNotReady("no type decision for $docUuid:$version")
        if (!outcomes.firstTime(docUuid, version)) return
        when (val projection = projector.project(input, decision)) {
            is Projection.Blocked -> {
                reject(
                    input,
                    docUuid,
                    version,
                    null,
                    projection.validationTrace,
                    projection.packVersion?.let(::mdePack),
                )
            }

            is Projection.Built -> {
                selectRelease(input, docUuid, version, decision, projection)
            }
        }
    }

    /** The release is selected once per built projection, before every check of the bytes (INV-REQ-590). */
    private fun selectRelease(
        input: BuildInput,
        docUuid: UUID,
        version: Int,
        decision: String,
        projection: Projection.Built,
    ) {
        val family = families.familyOf(input.familyRequest())
        when (val selection = releases.select(SpecificationFamily.valueOf(family), input.transactionDate)) {
            is ReleaseSelection.Refused -> {
                rejected.stage(
                    PayloadRejectedFacts(
                        entityRef = input.entityRef,
                        docUuid = docUuid,
                        version = version,
                        code = ReleaseRefusal.CODE,
                        validationTrace = null,
                        packVersions = projection.packVersion?.let(::mdePack),
                        releaseRefusal = selection.facts,
                    ),
                )
            }

            is ReleaseSelection.Selected -> {
                built(input, docUuid, version, decision, projection, family, selection.release.release.code)
            }
        }
    }

    private fun mdePack(packVersion: String) = listOf(PackVersionFact(MDE_PACK_TYPE, packVersion))

    private fun built(
        input: BuildInput,
        docUuid: UUID,
        version: Int,
        decision: String,
        projection: Projection.Built,
        family: String,
        release: String,
    ) {
        val bytes = projection.bytes
        if (PayloadSizeCheck.check(bytes.size.toLong(), 0).blocked) {
            reject(input, docUuid, version, PayloadSizeCheck.PAY_010, null)
            return
        }
        val result = layerOne.check(bytes, family)
        // both layers run whatever the other finds (INV-REQ-470 behaviour 2); without the pack nothing is staged
        val packContents = checkNotNull(projection.packContents) { "the projection has no MDE pack contents" }
        val mdeVersion = checkNotNull(projection.packVersion) { "the projection has no MDE pack version" }
        val completeness = layerTwo.check(bytes, packContents, release, decision)
        when (val verdict = ValidationVerdict.of(result.findings, completeness)) {
            is ValidationVerdict.Passed -> {
                val regeneration = regeneration(version, release, mdeVersion, result.packVersions)
                val facts = readyFacts(input, docUuid, version, decision, bytes, family, regeneration)
                record(facts, release, projection, result.packVersions)
                ready.publish(facts)
            }

            is ValidationVerdict.Blocked -> {
                reject(
                    input,
                    docUuid,
                    version,
                    verdict.codes().first(),
                    null,
                    mdePack(mdeVersion) + result.packVersions,
                    (result.decisions + verdict.missing.map { missingTerm(it, mdeVersion) }).ifEmpty { null },
                )
            }
        }
    }

    /** The decision of one missing term; the term id is its rule id (INV-REQ-473 behaviour 2). */
    private fun missingTerm(
        businessTermId: String,
        mdeVersion: String,
    ) = RejectionDecision(
        LayerOneSeverity.PAY_001,
        businessTermId,
        listOf(DecisionPackVersion(MDE_PACK_TYPE, mdeVersion)),
        emptyList(),
    )

    /**
     * The regeneration key of a passed build: the MDE version, then the Schematron version the check used
     * (INV-AC-29337); the other packs of layer one are not recorded.
     */
    private fun regeneration(
        version: Int,
        release: String,
        mdeVersion: String,
        layerOnePacks: List<PackVersionFact>,
    ): RegenerationFacts {
        val schematron = layerOnePacks.filter { it.packType == SCHEMATRON_PACK_TYPE }
        check(schematron.size <= 1) { "layer one returned more than one Schematron pack version" }
        return RegenerationFacts(version, release, mdePack(mdeVersion) + schematron)
    }

    private fun reject(
        input: BuildInput,
        docUuid: UUID,
        version: Int,
        code: String?,
        trace: String?,
        packVersions: List<PackVersionFact>? = null,
        decisions: List<RejectionDecision>? = null,
    ) = rejected.stage(
        PayloadRejectedFacts(input.entityRef, docUuid, version, code, trace, packVersions, decisions),
    )

    /**
     * Records what the build read, once, before `PayloadReady` is staged, in the caller's transaction (INV-AC-30262):
     * a projection that names no pack writes no record, and a recorder exception propagates.
     */
    private fun record(
        facts: PayloadReadyFacts,
        release: String,
        projection: Projection.Built,
        layerOnePacks: List<PackVersionFact>,
    ) {
        val identifier = projection.packIdentifier ?: return
        val mdeVersion = checkNotNull(projection.packVersion) { "a named pack has a version" }
        recorder.record(
            BuiltPayloadRecord(
                docUuid = facts.docUuid,
                version = facts.version,
                specificationFamily = facts.specificationVersion,
                specificationRelease = release,
                mdePackIdentifier = identifier,
                mdePackVersion = mdeVersion,
                schematronPackVersion = layerOnePacks.singleOrNull { it.packType == SCHEMATRON_PACK_TYPE }?.version,
                builtSha256 = facts.payloadSha256,
            ),
        )
    }

    private fun readyFacts(
        input: BuildInput,
        docUuid: UUID,
        version: Int,
        decision: String,
        bytes: ByteArray,
        family: String,
        regeneration: RegenerationFacts,
    ) = PayloadReadyFacts(
        entityRef = input.entityRef,
        docUuid = docUuid,
        version = version,
        submissionType = SubmissionType.fromDecision(decision).payloadSpelling,
        specificationVersion = family,
        payloadBytes = bytes,
        payloadSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
        aggregateId = input.aggregateId,
        regeneration = regeneration,
    )

    companion object {
        private const val MDE_PACK_TYPE = "MDE"

        /** The pack type of the Schematron item of layer one; the adapters declare their constants from it. */
        const val SCHEMATRON_PACK_TYPE = "schematron"

        /** The pack type of the severity override item of layer one; the adapters declare their constants from it. */
        const val SEVERITY_OVERRIDE_PACK_TYPE = "severity-override"
    }
}
