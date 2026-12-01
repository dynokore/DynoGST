package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.ObligationRegisterEntry
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.PriorSolutionHold
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.PriorSolutionHoldResolution
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.ProvisionalRegisterEntry
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.RaisedCode
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.Submission
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.VersionFailure
import com.dynokore.gst.submission.application.compliance.AgeBand
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingCriteria
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingSource
import com.dynokore.gst.submission.application.compliance.OpenExceptionGroup
import com.dynokore.gst.submission.application.compliance.OpenExceptionPage
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Arrays

/**
 * The last day of the first and of the second age band, in Singapore calendar days (INV-REQ-980). No default: the
 * values are required configuration, and a second value not above the first is refused.
 */
data class ExceptionAgeingBands(
    val firstEnd: Int,
    val secondEnd: Int,
) {
    init {
        require(firstEnd > 0) { "inv.exception-ageing.first-band-last-day must be greater than 0" }
        require(secondEnd > firstEnd) {
            "inv.exception-ageing.second-band-last-day must be greater than the first-band-last-day"
        }
    }

    val labels: List<String> = listOf("0-${firstEnd}d", "${firstEnd + 1}-${secondEnd}d", "${secondEnd + 1}d+")

    fun indexOf(age: Long): Int =
        when {
            age <= firstEnd -> 0
            age <= secondEnd -> 1
            else -> 2
        }
}

/**
 * [ExceptionAgeingSource] (INV-REQ-980, INV-AC-29878): the open exceptions of the stored sources of one tenant, derived
 * at read time from recorded state (no copy of it): the raised codes (`raised_code`), the SUB-017 holds without a
 * resolution row, the REJECTED and DEAD_LETTERED versions (code and instant of their latest `version_failure` row of
 * the current state) and the provisional entries with a stored reason code. Closing rules are those of the owner
 * answers; "acknowledged" is `acknowledgement_id` not null, "later" a higher version of the same document.
 *
 * An open item whose fact is missing (no period by any route, or no failure row) makes the read throw
 * [IllegalStateException]; one log line names the document id and no value. One read transaction, the tenant in every
 * predicate as well as in row level security, no write. Groups are ordered by (code, entityRef, periodRef) bytewise
 * (collation C) and paged by a keyset cursor bound to the two filters.
 */
@Suppress("TooManyFunctions")
class JooqExceptionAgeing(
    private val dsl: DSLContext,
    private val runner: TransactionRunner,
    private val clock: Clock,
    private val bands: ExceptionAgeingBands,
) : ExceptionAgeingSource {
    private val raised = RaisedCode.RAISED_CODE
    private val hold = PriorSolutionHold.PRIOR_SOLUTION_HOLD
    private val resolution = PriorSolutionHoldResolution.PRIOR_SOLUTION_HOLD_RESOLUTION
    private val failure = VersionFailure.VERSION_FAILURE
    private val provisional = ProvisionalRegisterEntry.PROVISIONAL_REGISTER_ENTRY
    private val entry = ObligationRegisterEntry.OBLIGATION_REGISTER_ENTRY
    private val version = Submission.SUBMISSION_

    override fun page(
        tenant: TenantId,
        criteria: ExceptionAgeingCriteria,
    ): OpenExceptionPage {
        val filters = listOf(filterKey(criteria.entityRef), filterKey(criteria.periodRef))
        val after = criteria.cursor?.let { KeysetCursor.decode(it, AGEING, filters, KEY_SIZE) }
        val items = runner.inTransaction { openItems(tenant) }
        val today = LocalDate.now(clock.withZone(SINGAPORE))
        val groups =
            items
                .filter { criteria.entityRef == null || it.entityRef == criteria.entityRef }
                .filter { criteria.periodRef == null || it.periodRef == criteria.periodRef }
                .groupBy { Triple(it.code, it.entityRef, it.periodRef) }
                .toSortedMap(GROUP_ORDER)
                .filterKeys { key ->
                    after == null || GROUP_ORDER.compare(key, Triple(after[0], after[1], after[2])) > 0
                }.entries
                .take(criteria.limit + 1)
        val page = groups.take(criteria.limit).map { (key, members) -> group(key, members, today) }
        val next =
            page.lastOrNull()?.takeIf { groups.size > criteria.limit }?.let {
                KeysetCursor.encode(AGEING, filters, listOf(it.code, it.entityRef, it.periodRef))
            }
        return OpenExceptionPage(page, next)
    }

    private fun group(
        key: Triple<String, String, String>,
        members: List<Item>,
        today: LocalDate,
    ): OpenExceptionGroup {
        val counts = IntArray(BAND_COUNT)
        members.forEach { counts[bands.indexOf(ageOf(it.raisedAt, today))]++ }
        return OpenExceptionGroup(
            code = key.first,
            entityRef = key.second,
            periodRef = key.third,
            openCount = members.size,
            oldestRaisedAt = members.minOf { it.raisedAt },
            ageBuckets = bands.labels.mapIndexed { i, label -> AgeBand(label, counts[i]) },
        )
    }

    /** Singapore date of the read minus Singapore date of the raise; a negative age counts as 0. */
    private fun ageOf(
        raisedAt: Instant,
        today: LocalDate,
    ): Long = maxOf(0L, ChronoUnit.DAYS.between(raisedAt.atZone(SINGAPORE).toLocalDate(), today))

    private class Item(
        val doc: String,
        val version: Int,
        val code: String,
        val entityRef: String,
        val periodRef: String,
        val raisedAt: Instant,
    )

    /** A fact before its period is settled: [period] null means the stored period of the fact is null. */
    private class Fact(
        val doc: String,
        val version: Int,
        val code: String,
        val entityRef: String,
        val period: String?,
        val raisedAt: Instant,
    )

    private class VersionRow(
        val state: String,
        val acknowledged: Boolean,
    )

    private fun openItems(tenant: TenantId): List<Item> {
        val t = tenant.value
        val failed = failedVersions(t)
        val raisedRows = raisedCodes(t)
        val docs = (raisedRows.map { it.doc } + failed.map { it.first }).toSet()
        val versions = versionsOf(t, docs)
        val facts =
            raisedRows.filter { isOpenRaised(it, versions) } +
                holds(t) +
                failures(t, failed, versions) +
                provisionals(t)
        val fallback = periodsOf(t, facts.filter { it.period == null }.map { it.doc }.toSet())
        return facts
            .map { f ->
                val period =
                    f.period ?: fallback[f.doc] ?: run {
                        LOG.warn("exception ageing: no period for document {}", f.doc)
                        error("exception ageing: an open item has no period")
                    }
                Item(f.doc, f.version, f.code, f.entityRef, period, f.raisedAt)
            }.distinctBy { Triple(it.doc, it.version, it.code) }
    }

    private fun raisedCodes(t: java.util.UUID): List<Fact> =
        dsl
            .select(
                raised.DOC_UUID,
                raised.VERSION,
                raised.CODE,
                raised.ENTITY_REF,
                raised.PERIOD_REF,
                raised.RAISED_AT,
            ).from(raised)
            .where(raised.TENANT_ID.eq(t))
            .orderBy(raised.SEQ)
            .fetch()
            .map {
                Fact(
                    checkNotNull(it.get(raised.DOC_UUID)),
                    checkNotNull(it.get(raised.VERSION)),
                    checkNotNull(it.get(raised.CODE)),
                    checkNotNull(it.get(raised.ENTITY_REF)),
                    it.get(raised.PERIOD_REF),
                    checkNotNull(it.get(raised.RAISED_AT)).toInstant(),
                )
            }

    /** The closing rules per code; a code other than the four, or a version row that is missing, stays open. */
    private fun isOpenRaised(
        fact: Fact,
        versions: Map<String, Map<Int, VersionRow>>,
    ): Boolean {
        val doc = versions[fact.doc].orEmpty()
        val own = doc[fact.version]
        val acknowledgedFrom = doc.any { (v, row) -> v >= fact.version && row.acknowledged }
        return when (fact.code) {
            "SUB-010" -> !acknowledgedFrom
            "SUB-011" -> own == null || own.state == LifecycleState.AWAITING_PRECEDING.name
            "SUB-012", "SUB-013" -> !acknowledgedFrom && (own == null || own.state !in ENDED_STATES)
            else -> true
        }
    }

    private fun holds(t: java.util.UUID): List<Fact> =
        dsl
            .select(hold.DOC_UUID, hold.VERSION, hold.CODE, hold.ENTITY_REF, hold.PERIOD_REF, hold.RAISED_AT)
            .from(hold)
            .leftJoin(resolution)
            .on(resolution.TENANT_ID.eq(hold.TENANT_ID))
            .and(resolution.DOC_UUID.eq(hold.DOC_UUID))
            .and(resolution.VERSION.eq(hold.VERSION))
            .where(hold.TENANT_ID.eq(t))
            .and(resolution.DOC_UUID.isNull)
            .orderBy(hold.DOC_UUID, hold.VERSION)
            .fetch()
            .map {
                Fact(
                    checkNotNull(it.get(hold.DOC_UUID)),
                    checkNotNull(it.get(hold.VERSION)),
                    checkNotNull(it.get(hold.CODE)),
                    checkNotNull(it.get(hold.ENTITY_REF)),
                    it.get(hold.PERIOD_REF),
                    checkNotNull(it.get(hold.RAISED_AT)).toInstant(),
                )
            }

    private fun failedVersions(t: java.util.UUID): List<Triple<String, Int, String>> =
        dsl
            .select(version.DOC_UUID, version.VERSION, version.STATE)
            .from(version)
            .where(version.TENANT_ID.eq(t))
            .and(version.STATE.`in`(LifecycleState.REJECTED.name, LifecycleState.DEAD_LETTERED.name))
            .fetch()
            .map {
                Triple(
                    checkNotNull(it.get(version.DOC_UUID)),
                    checkNotNull(it.get(version.VERSION)),
                    checkNotNull(it.get(version.STATE)),
                )
            }

    /** A REJECTED or DEAD_LETTERED version is open while no later version of its document is acknowledged. */
    private fun failures(
        t: java.util.UUID,
        failed: List<Triple<String, Int, String>>,
        versions: Map<String, Map<Int, VersionRow>>,
    ): List<Fact> {
        val open =
            failed.filter { (doc, v, _) ->
                versions[doc].orEmpty().none { (other, row) ->
                    other > v &&
                        row.acknowledged
                }
            }
        val latest = latestFailures(t, open.map { it.first }.toSet())
        return open.map { (doc, v, state) ->
            val row =
                latest[Triple(doc, v, state)] ?: run {
                    LOG.warn("exception ageing: no failure row for document {}", doc)
                    error("exception ageing: an open failed version has no failure row")
                }
            row
        }
    }

    private fun latestFailures(
        t: java.util.UUID,
        docs: Set<String>,
    ): Map<Triple<String, Int, String>, Fact> {
        val out = HashMap<Triple<String, Int, String>, Fact>()
        docs.chunked(CHUNK).forEach { part ->
            dsl
                .select(
                    failure.DOC_UUID,
                    failure.VERSION,
                    failure.STATE,
                    failure.CODE,
                    failure.ENTITY_REF,
                    failure.PERIOD_REF,
                    failure.RAISED_AT,
                ).from(failure)
                .where(failure.TENANT_ID.eq(t))
                .and(failure.DOC_UUID.`in`(part))
                .orderBy(failure.SEQ)
                .fetch()
                .forEach {
                    val doc = checkNotNull(it.get(failure.DOC_UUID))
                    val v = checkNotNull(it.get(failure.VERSION))
                    val state = checkNotNull(it.get(failure.STATE))
                    out[Triple(doc, v, state)] =
                        Fact(
                            doc,
                            v,
                            checkNotNull(it.get(failure.CODE)),
                            checkNotNull(it.get(failure.ENTITY_REF)),
                            it.get(failure.PERIOD_REF),
                            checkNotNull(it.get(failure.RAISED_AT)).toInstant(),
                        )
                }
        }
        return out
    }

    private fun provisionals(t: java.util.UUID): List<Fact> =
        dsl
            .select(
                provisional.DOC_UUID,
                provisional.REASON_CODE,
                provisional.ENTITY_REF,
                provisional.PERIOD_REF,
                provisional.HELD_AT,
            ).from(provisional)
            .where(provisional.TENANT_ID.eq(t))
            .and(provisional.REASON_CODE.isNotNull)
            .orderBy(provisional.DOC_UUID)
            .fetch()
            .map {
                Fact(
                    checkNotNull(it.get(provisional.DOC_UUID)),
                    FIRST_VERSION,
                    checkNotNull(it.get(provisional.REASON_CODE)),
                    checkNotNull(it.get(provisional.ENTITY_REF)),
                    it.get(provisional.PERIOD_REF),
                    checkNotNull(it.get(provisional.HELD_AT)).toInstant(),
                )
            }

    /** The state and acknowledgement of every version of each document in [docs]. */
    private fun versionsOf(
        t: java.util.UUID,
        docs: Set<String>,
    ): Map<String, Map<Int, VersionRow>> {
        val out = HashMap<String, MutableMap<Int, VersionRow>>()
        docs.chunked(CHUNK).forEach { part ->
            dsl
                .select(version.DOC_UUID, version.VERSION, version.STATE, version.ACKNOWLEDGEMENT_ID)
                .from(version)
                .where(version.TENANT_ID.eq(t))
                .and(version.DOC_UUID.`in`(part))
                .fetch()
                .forEach {
                    out.getOrPut(
                        checkNotNull(it.get(version.DOC_UUID)),
                    ) { HashMap() }[checkNotNull(it.get(version.VERSION))] =
                        VersionRow(checkNotNull(it.get(version.STATE)), it.get(version.ACKNOWLEDGEMENT_ID) != null)
                }
        }
        return out
    }

    /** The period of the register entry of a document, else of its provisional entry. */
    private fun periodsOf(
        t: java.util.UUID,
        docs: Set<String>,
    ): Map<String, String> {
        val out = HashMap<String, String>()
        docs.chunked(CHUNK).forEach { part ->
            dsl
                .select(provisional.DOC_UUID, provisional.PERIOD_REF)
                .from(provisional)
                .where(provisional.TENANT_ID.eq(t))
                .and(provisional.DOC_UUID.`in`(part))
                .fetch()
                .forEach {
                    out[checkNotNull(it.get(provisional.DOC_UUID))] =
                        checkNotNull(it.get(provisional.PERIOD_REF))
                }
            dsl
                .select(entry.DOC_UUID, entry.PERIOD_REF)
                .from(entry)
                .where(entry.TENANT_ID.eq(t))
                .and(entry.DOC_UUID.`in`(part))
                .fetch()
                .forEach { out[checkNotNull(it.get(entry.DOC_UUID))] = checkNotNull(it.get(entry.PERIOD_REF)) }
        }
        return out
    }

    private fun filterKey(value: String?) = value?.let { "=$it" } ?: "-"

    private companion object {
        const val AGEING = "exception-ageing"
        const val KEY_SIZE = 3
        const val BAND_COUNT = 3
        const val CHUNK = 5000
        const val FIRST_VERSION = 1
        val SINGAPORE: ZoneId = ZoneId.of("Asia/Singapore")
        val LOG: Logger = LoggerFactory.getLogger(JooqExceptionAgeing::class.java)
        val ENDED_STATES =
            setOf(LifecycleState.SUPERSEDED.name, LifecycleState.CANCELLED.name, LifecycleState.WITHDRAWN.name)

        /** Collation C: the bytes of the UTF-8 text, unsigned, code by code. */
        val GROUP_ORDER: Comparator<Triple<String, String, String>> =
            Comparator { a, b ->
                listOf(a.first to b.first, a.second to b.second, a.third to b.third)
                    .map { (x, y) ->
                        Arrays.compareUnsigned(
                            x.toByteArray(StandardCharsets.UTF_8),
                            y.toByteArray(StandardCharsets.UTF_8),
                        )
                    }.firstOrNull { it != 0 } ?: 0
            }
    }
}
