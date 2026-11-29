package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.application.build.MdeLayerTwoCheck
import com.dynokore.gst.payload.domain.IrasStatus
import com.dynokore.gst.payload.domain.MdeCompleteness
import com.dynokore.gst.payload.domain.MdeResult
import com.dynokore.gst.payload.domain.MdeRow
import com.dynokore.gst.payload.domain.SubmissionType
import com.dynokore.platform.integrationcanon.xml.HardenedXml
import org.w3c.dom.Document
import org.w3c.dom.NodeList
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import javax.xml.XMLConstants
import javax.xml.namespace.NamespaceContext
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathExpressionException
import javax.xml.xpath.XPathFactory

/**
 * Layer two over the rows of the MDE pack contents (`rules/schemas/mde-pack-contents.schema.json`) and the built
 * payload bytes. Fail closed: contents it cannot read in full, a payload that is neither a UBL Invoice nor a UBL
 * CreditNote, and a syntax path that does not compile raise an error; no row or entry is skipped. Unknown members are
 * ignored (the contract is tolerant). A repeated JSON member name is refused, because keeping one of the two values
 * would skip the other. The bytes are parsed with [HardenedXml] (no document type declaration).
 *
 * A term of a row that lists the document type is read only through the syntax path of the row's entry whose
 * `specificationVersion` equals the release exactly (INV-REQ-486 behaviour 2); with no such entry it has no value.
 *
 * Rows of status MANDATORY_IN_SCENARIOS are NOT enforced: [MdeCompleteness.check] is called with no scenario, because
 * no published source says how the scenarios of a document are determined; that design question is open at
 * INV-REQ-483.
 */
class PackMdeLayerTwoCheck : MdeLayerTwoCheck {
    override fun check(
        bytes: ByteArray,
        packContents: String,
        release: String,
        submissionType: String,
    ): MdeResult {
        val rows = PackRows.parse(packContents)
        val payload = PayloadTerms.parse(bytes)
        val values =
            rows
                .filter { payload.documentTypeCode in it.row.documentTypeCodes }
                .associate { it.row.businessTermId to it.paths[release]?.let(payload::valueAt) }
        return MdeCompleteness.check(
            rows.map { it.row },
            payload.documentTypeCode,
            enumMember<SubmissionType>(submissionType, "submissionType"),
            emptySet(),
            values,
        )
    }
}

/** One row of the pack: the plain [row] and its syntax path per specification version. */
private class PackRow(
    val row: MdeRow,
    val paths: Map<String, String>,
)

/** The strict reading of the `rows` of the pack contents text. */
private object PackRows {
    private val DOCUMENT_TYPE_CODES = setOf("380", "381")

    private val mapper =
        JsonMapper
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

    fun parse(contents: String): List<PackRow> {
        val pack = mapper.readTree(contents)
        require(pack.isObject) { "pack contents must be a JSON object" }
        val rows = array(pack, "rows").map(::row)
        requireUnique(rows.map { it.row.businessTermId }, "businessTermId")
        return rows
    }

    private fun row(node: JsonNode): PackRow {
        require(node.isObject) { "a row must be a JSON object" }
        val documentTypeCodes = strings(node, "documentTypeCodes")
        require(DOCUMENT_TYPE_CODES.containsAll(documentTypeCodes)) { "documentTypeCodes must be 380 or 381" }
        val submissionTypes =
            strings(node, "submissionTypes").map { enumMember<SubmissionType>(it, "submissionTypes") }
        val scenarios =
            if (node.has("requiredInScenarios")) {
                elements(node, "requiredInScenarios").map { string(it, "requiredInScenarios") }
            } else {
                emptyList()
            }
        val bindings = array(node, "specifications").map(::binding)
        requireUnique(bindings.map { it.first }, "specificationVersion")
        return PackRow(
            MdeRow(
                businessTermId = string(node.get("businessTermId"), "businessTermId"),
                documentTypeCodes = documentTypeCodes.toSet(),
                submissionTypes = submissionTypes.toSet(),
                irasStatus = enumMember<IrasStatus>(string(node.get("irasStatus"), "irasStatus"), "irasStatus"),
                requiredInScenarios = scenarios.toSet(),
            ),
            bindings.toMap(),
        )
    }

    private fun binding(node: JsonNode): Pair<String, String> {
        require(node.isObject) { "a specifications entry must be a JSON object" }
        return string(node.get("specificationVersion"), "specificationVersion") to
            string(node.get("syntaxPath"), "syntaxPath")
    }

    private fun elements(
        node: JsonNode,
        member: String,
    ): List<JsonNode> {
        val value = node.get(member)
        require(value != null && value.isArray) { "$member must be an array" }
        return value.values().toList()
    }

    /** The elements of a member that must be a non-empty array. */
    private fun array(
        node: JsonNode,
        member: String,
    ): List<JsonNode> = elements(node, member).also { require(it.isNotEmpty()) { "$member must not be empty" } }

    private fun strings(
        node: JsonNode,
        member: String,
    ): List<String> = array(node, member).map { string(it, member) }

    private fun string(
        value: JsonNode?,
        member: String,
    ): String {
        require(value != null && value.isString) { "$member must be a string" }
        return value.stringValue()
    }

    private fun requireUnique(
        keys: List<String>,
        member: String,
    ) = require(keys.size == keys.toSet().size) { "$member must be unique" }
}

private inline fun <reified E : Enum<E>> enumMember(
    text: String,
    member: String,
): E = requireNotNull(enumValues<E>().firstOrNull { it.name == text }) { "$member is not a known value" }

/** The built payload: the document type code its UBL root gives and the terms its syntax paths select. */
private class PayloadTerms(
    private val document: Document,
    private val root: UblRoot,
) {
    val documentTypeCode: String get() = root.documentTypeCode

    /** The text of the first node [path] selects whose text is not blank, or null when there is none. */
    fun valueAt(path: String): String? {
        val xpath =
            XPathFactory
                .newInstance()
                .also { it.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                .newXPath()
        xpath.namespaceContext = namespaces()
        val nodes =
            try {
                xpath.compile(rewritten(path)).evaluate(document, XPathConstants.NODESET) as NodeList
            } catch (e: XPathExpressionException) {
                throw IllegalArgumentException("syntaxPath does not compile to a node selection: $path", e)
            }
        return (0 until nodes.length)
            .asSequence()
            .mapNotNull { nodes.item(it).textContent }
            .firstOrNull { it.isNotBlank() }
    }

    /**
     * The first step `Invoice` is read as `CreditNote` for 381, and a first step that names a UBL root gets the `root`
     * prefix, bound to the namespace of the document's type; nothing else is rewritten.
     */
    private fun rewritten(path: String): String {
        val step = path.removePrefix("/").substringBefore('/')
        val rest = path.removePrefix("/").removePrefix(step)
        val mapped = if (root == UblRoot.CREDIT_NOTE && step == UblRoot.INVOICE.localName) root.localName else step
        return if (UblRoot.entries.any { it.localName == mapped }) "/root:$mapped$rest" else path
    }

    /** Exactly three prefixes: cbc, cac and root (never read from the document); any other does not resolve. */
    private fun namespaces() =
        object : NamespaceContext {
            override fun getNamespaceURI(prefix: String?): String =
                when (prefix) {
                    "cbc" -> CBC
                    "cac" -> CAC
                    "root" -> root.namespace
                    else -> XMLConstants.NULL_NS_URI
                }

            override fun getPrefix(namespaceURI: String?): String? = null

            override fun getPrefixes(namespaceURI: String?): Iterator<String> = emptyList<String>().iterator()
        }

    companion object {
        private const val CBC = "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2"
        private const val CAC = "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2"

        fun parse(bytes: ByteArray): PayloadTerms {
            val document =
                HardenedXml
                    .documentBuilderFactory()
                    .also { it.isNamespaceAware = true }
                    .newDocumentBuilder()
                    .parse(bytes.inputStream())
            val element = document.documentElement
            val root =
                requireNotNull(
                    UblRoot.entries.firstOrNull {
                        it.namespace == element.namespaceURI && it.localName == element.localName
                    },
                ) { "the payload root is neither a UBL Invoice nor a UBL CreditNote" }
            return PayloadTerms(document, root)
        }
    }
}

private enum class UblRoot(
    val documentTypeCode: String,
    val localName: String,
    val namespace: String,
) {
    INVOICE("380", "Invoice", "urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"),
    CREDIT_NOTE("381", "CreditNote", "urn:oasis:names:specification:ubl:schema:xsd:CreditNote-2"),
}
