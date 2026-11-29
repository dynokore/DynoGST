package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.application.compliance.PackActivation
import com.dynokore.gst.submission.application.compliance.PackActivationHistorySource
import com.dynokore.gst.submission.application.compliance.PackActivationSlice
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.PackActivation as PackActivationTable

/** A cursor that does not decode, or was made by another read or for other filters (API-18). */
class UnreadableCursor : IllegalArgumentException("the cursor is not one of this read and these filters")

/**
 * [PackActivationHistorySource] over `submission.pack_activation` (INV-REQ-980): ascending (activated_at, event_id),
 * the event id compared byte-wise so that the order does not depend on the database collation; keyset paging with no
 * offset and no total. One read transaction, the tenant in the WHERE clause as well as in row level security (CS-19),
 * no write.
 */
class JooqPackActivationHistory(
    private val dsl: DSLContext,
    private val runner: TransactionRunner,
) : PackActivationHistorySource {
    override fun page(
        tenant: TenantId,
        entityRef: String,
        cursor: String?,
        limit: Int,
    ): PackActivationSlice {
        val p = PackActivationTable.PACK_ACTIVATION
        val filters = listOf(entityRef)
        val eventId = p.EVENT_ID.collate(DSL.collation(DSL.name("C")))
        val after = cursor?.let { positionOf(KeysetCursor.decode(it, HISTORY, filters, POSITION_SIZE)) }
        val records =
            runner.inTransaction {
                dsl
                    .selectFrom(p)
                    .where(p.TENANT_ID.eq(tenant.value))
                    .and(p.ENTITY_REF.eq(entityRef))
                    .and(
                        after?.let { (at, id) ->
                            p.ACTIVATED_AT.gt(at).or(p.ACTIVATED_AT.eq(at).and(eventId.gt(id)))
                        } ?: DSL.noCondition(),
                    ).orderBy(p.ACTIVATED_AT.asc(), eventId.asc())
                    .limit(limit + 1)
                    .fetch()
            }
        val activations =
            records.take(limit).map {
                PackActivation(
                    eventId = checkNotNull(it.eventId),
                    entityRef = checkNotNull(it.entityRef),
                    packId = checkNotNull(it.packId),
                    packLabel = checkNotNull(it.packLabel),
                    effectiveFrom = checkNotNull(it.effectiveFrom),
                    effectiveTo = it.effectiveTo,
                    activatedBy = checkNotNull(it.activatedBy),
                    activatedAt = checkNotNull(it.activatedAt).toInstant(),
                )
            }
        val next =
            activations.lastOrNull()?.takeIf { records.size > limit }?.let {
                KeysetCursor.encode(HISTORY, filters, listOf(it.activatedAt.toString(), it.eventId))
            }
        return PackActivationSlice(activations, next)
    }

    /** A time the database cannot hold is as unreadable as one that does not parse. */
    private fun positionOf(key: List<String>): Pair<OffsetDateTime, String> {
        val at =
            runCatching { Instant.parse(key[0]).atOffset(ZoneOffset.UTC) }
                .getOrNull()
                ?.takeIf { it.year in READABLE_YEARS }
                ?: throw UnreadableCursor()
        return at to key[1]
    }

    private companion object {
        const val HISTORY = "pack-activations"
        const val POSITION_SIZE = 2
        val READABLE_YEARS = 1..9999
    }
}

/** An opaque cursor: the read it belongs to, the filters that produced it and the key of the page's last row. */
internal object KeysetCursor {
    private const val SEPARATOR = "\u0000"

    fun encode(
        read: String,
        filters: List<String>,
        key: List<String>,
    ): String =
        Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                (listOf(read) + filters + key).joinToString(SEPARATOR).toByteArray(StandardCharsets.UTF_8),
            )

    fun decode(
        cursor: String,
        read: String,
        filters: List<String>,
        keySize: Int,
    ): List<String> {
        val parts =
            runCatching {
                String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split(SEPARATOR)
            }.getOrNull()
        val head = listOf(read) + filters
        val valid =
            parts != null &&
                parts.size == head.size + keySize &&
                parts.take(head.size) == head &&
                parts.drop(head.size).all { it.isNotEmpty() }
        if (!valid) throw UnreadableCursor()
        return parts.drop(head.size)
    }
}
