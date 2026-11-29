package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.index.SearchDocumentsQuery
import com.dynokore.gst.consoleBff.application.index.SearchDocumentsResult
import com.dynokore.gst.consoleBff.contract.api.DocumentsApi
import com.dynokore.gst.consoleBff.contract.model.DocumentSearchPage
import com.dynokore.gst.consoleBff.domain.index.DocumentSearchCriteria
import com.dynokore.gst.consoleBff.domain.index.IndexState
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.http.StoredResponse
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.util.UriUtils
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import com.dynokore.gst.consoleBff.application.index.DocumentSearchHit as IndexHit
import com.dynokore.gst.consoleBff.contract.model.DocumentSearchHit as HitItem

/** The searchDocuments use case as the controller calls it; [DocumentSearchConfiguration] binds the caller. */
fun interface DocumentSearch {
    fun search(query: SearchDocumentsQuery): SearchDocumentsResult
}

/** A refusal carrying its closed problem answer; [DocumentSearchController] writes it. */
class DocumentSearchRefusal(
    val answer: StoredResponse,
) : RuntimeException(null, null, false, false)

/**
 * GET /bff/document-search (INV-REQ-1037): the page of the search use case as JSON, or the same hits as CSV when the
 * Accept header prefers `text/csv`. The route is admitted by the read filter on the key of the table; the entities are
 * decided again in the use case per request (INV-Q-10027). A member a hit does not hold is omitted, never guessed. A
 * hit without a document number, which the contract requires, fails the whole call: it is never filled or dropped.
 */
@RestController
open class DocumentSearchController(
    private val documentSearch: DocumentSearch,
) : DocumentsApi {
    private val log = LoggerFactory.getLogger(DocumentSearchController::class.java)

    @Suppress("LongParameterList") // the generated signature of the contract's parameters
    override fun searchDocuments(
        entityRef: String?,
        documentNumber: String?,
        docUuid: UUID?,
        acknowledgementId: String?,
        counterparty: String?,
        amountFrom: String?,
        amountTo: String?,
        dateFrom: LocalDate?,
        dateTo: LocalDate?,
        state: String?,
        categoryCode: String?,
        errorCode: String?,
        limit: Int,
        cursor: String?,
    ): ResponseEntity<DocumentSearchPage> {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
        val principal = request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) as? String
        val tenant = request.getAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE) as? String
        if (principal == null || tenant == null) refuse(Problems.unauthenticated(correlation()))
        val criteria =
            DocumentSearchCriteria(
                entityRef = entityRef,
                documentNumber = documentNumber,
                docUuid = docUuid?.toString(),
                acknowledgementId = acknowledgementId,
                counterparty = counterparty,
                amountFrom = amountFrom?.let(::BigDecimal),
                amountTo = amountTo?.let(::BigDecimal),
                dateFrom = dateFrom,
                dateTo = dateTo,
                state = state?.let(::stateOf),
                categoryCode = categoryCode,
                errorCode = errorCode,
                // the generated signature carries the contract default; an absent limit is the configured default
                limit = limit.takeUnless { request.getParameter(LIMIT).isNullOrEmpty() },
                cursor = cursor,
            )
        return when (val result = search(SearchDocumentsQuery(tenant, principal, criteria))) {
            is SearchDocumentsResult.Found -> {
                render(request, result.page.items.map(::toItem), result.page.nextCursor)
            }

            SearchDocumentsResult.Forbidden -> {
                refuse(Problems.accessDenied(correlation()))
            }

            SearchDocumentsResult.BadLimit -> {
                refuse(Problems.contractViolation("limit is out of bounds", correlation()))
            }
        }
    }

    /**
     * Only the index reader rejects a cursor, with an IllegalArgumentException: on a request that carries one it is
     * the client's error (OWASP ASVS V5: reject, never silently correct). Without a cursor it is not mapped.
     */
    private fun search(query: SearchDocumentsQuery): SearchDocumentsResult =
        try {
            documentSearch.search(query)
        } catch (e: IllegalArgumentException) {
            if (query.criteria.cursor == null) throw e
            log.debug("document search refused the cursor", e)
            refuse(Problems.contractViolation("cursor is not valid", correlation()))
        }

    @ExceptionHandler(DocumentSearchRefusal::class)
    fun refusal(refusal: DocumentSearchRefusal): ResponseEntity<String> = write(refusal.answer)

    /** A parameter the contract bounds (limit above its maximum, a malformed amount) fails the generated validation. */
    @ExceptionHandler(HandlerMethodValidationException::class)
    fun invalidParameter(): ResponseEntity<String> =
        write(Problems.contractViolation("a request parameter is out of bounds", correlation()))

    /** jakarta's ConstraintViolationException is matched by class name (no compile dependency on it). */
    @ExceptionHandler(RuntimeException::class)
    fun constraintViolation(failure: RuntimeException): ResponseEntity<String> {
        if (failure.javaClass.name != CONSTRAINT_VIOLATION) throw failure
        return invalidParameter()
    }

    private fun write(answer: StoredResponse): ResponseEntity<String> =
        ResponseEntity
            .status(answer.status)
            .header(HttpHeaders.CONTENT_TYPE, Problems.CONTENT_TYPE)
            .body(answer.body)

    private fun toItem(hit: IndexHit): HitItem {
        val documentNumber = hit.documentNumber
        if (documentNumber == null) {
            log.error("document search hit without a document number: {} version {}", hit.docUuid, hit.version)
            refuse(Problems.serverError(correlation()))
        }
        return HitItem(
            docUuid = UUID.fromString(hit.docUuid),
            entityRef = hit.entityRef,
            documentNumber = documentNumber,
            version = Math.toIntExact(hit.version),
            state = hit.state.name,
            acknowledgementId = hit.acknowledgementId,
            issueDate = hit.issueDate,
        )
    }

    /** The generated signature names the JSON page only; the CSV body is text, so the type is erased here. */
    @Suppress("UNCHECKED_CAST")
    private fun render(
        request: HttpServletRequest,
        items: List<HitItem>,
        nextCursor: String?,
    ): ResponseEntity<DocumentSearchPage> =
        if (DocumentSearchCsv.preferred(request)) {
            ResponseEntity
                .ok()
                .header(HttpHeaders.CONTENT_TYPE, DocumentSearchCsv.CONTENT_TYPE)
                .headers { headers ->
                    nextCursor?.let { headers.add(HttpHeaders.LINK, DocumentSearchCsv.nextLink(request, it)) }
                }.body(DocumentSearchCsv.render(items)) as ResponseEntity<DocumentSearchPage>
        } else {
            ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(DocumentSearchPage(items, nextCursor))
        }

    private fun stateOf(wire: String): IndexState =
        IndexState.entries.firstOrNull { it.name == wire }
            ?: refuse(Problems.contractViolation("state is not a known value", correlation()))

    private fun refuse(answer: StoredResponse): Nothing = throw DocumentSearchRefusal(answer)

    private fun correlation(): String = CorrelationContext.currentCorrelationId()?.value ?: "http:${UUID.randomUUID()}"

    private companion object {
        const val CONSTRAINT_VIOLATION = "jakarta.validation.ConstraintViolationException"
        const val LIMIT = "limit"
    }
}

/** The CSV form of a search page and the Accept header choice between it and JSON. */
internal object DocumentSearchCsv {
    const val CONTENT_TYPE = "text/csv;charset=UTF-8"
    private const val CRLF = "\r\n"
    private const val FORMULA_STARTS = "=+-@\t\r"
    private const val QUOTED = ",\"\r\n"
    private const val EXACT = 2
    private const val CURSOR = "cursor"
    private val CSV = MediaType("text", "csv")
    private val HEADER =
        listOf("docUuid", "entityRef", "documentNumber", "version", "state", "acknowledgementId", "issueDate")

    /**
     * CSV when the Accept header gives `text/csv` a higher quality than `application/json` (RFC 9110 section 12.5.1:
     * the most specific range that covers a type sets its quality), or the same quality while naming only `text/csv`.
     * JSON is the default.
     */
    fun preferred(request: HttpServletRequest): Boolean {
        val ranges =
            MediaType.parseMediaTypes(
                request
                    .getHeaders(HttpHeaders.ACCEPT)
                    .toList(),
            )
        val csv = preference(ranges, CSV)
        val json = preference(ranges, MediaType.APPLICATION_JSON)
        return csv.first > json.first || (csv.first > 0 && csv.first == json.first && csv.second && !json.second)
    }

    /** The quality of [type] under [ranges] (0 when none covers it) and whether a range names it exactly. */
    private fun preference(
        ranges: List<MediaType>,
        type: MediaType,
    ): Pair<Double, Boolean> {
        val best =
            ranges
                .filter { it.includes(type) }
                .maxByOrNull { specificity(it) }
        return if (best == null) 0.0 to false else best.qualityValue to (specificity(best) == EXACT)
    }

    private fun specificity(range: MediaType): Int =
        when {
            range.isWildcardType -> 0
            range.isWildcardSubtype -> 1
            else -> EXACT
        }

    /**
     * The next page of a CSV answer, whose body has no member for it: an RFC 8288 link whose target is a query-only
     * RFC 3986 reference. It repeats the request's query with `cursor` set to [nextCursor]. Every character outside the
     * unreserved set of each name and value is percent-encoded, so none of them can end the target or the header.
     */
    fun nextLink(
        request: HttpServletRequest,
        nextCursor: String,
    ): String {
        val kept =
            request.parameterMap
                .filterKeys { it != CURSOR }
                .flatMap { (name, values) -> values.map { name to it } }
        val query = (kept + (CURSOR to nextCursor)).joinToString("&") { "${encode(it.first)}=${encode(it.second)}" }
        return "<?$query>; rel=\"next\""
    }

    private fun encode(part: String): String = UriUtils.encode(part, Charsets.UTF_8)

    /** RFC 4180: a header of the contract member names in contract order, CRLF lines, an absent member empty. */
    fun render(items: List<HitItem>): String {
        val rows =
            items.map {
                listOf(
                    it.docUuid.toString(),
                    it.entityRef,
                    it.documentNumber,
                    it.version.toString(),
                    it.state,
                    it.acknowledgementId.orEmpty(),
                    it.issueDate?.toString().orEmpty(),
                )
            }
        return (listOf(HEADER) + rows).joinToString("") { row ->
            row.joinToString(",", postfix = CRLF) { cell(it) }
        }
    }

    /** A cell a spreadsheet would read as a formula is prefixed with a single quote (OWASP CSV injection). */
    private fun cell(value: String): String {
        val safe = if (value.isNotEmpty() && value.first() in FORMULA_STARTS) "'$value" else value
        return if (safe.any { it in QUOTED }) "\"${safe.replace("\"", "\"\"")}\"" else safe
    }
}
