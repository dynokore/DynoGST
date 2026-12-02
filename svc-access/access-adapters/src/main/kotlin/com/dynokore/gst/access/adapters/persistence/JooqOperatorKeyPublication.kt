package com.dynokore.gst.access.adapters.persistence

import com.dynokore.gst.access.adapters.events.OperatorSessionKeysChangedOutbox
import com.dynokore.gst.access.adapters.events.PublishedKey
import com.dynokore.gst.access.adapters.persistence.jooq.tables.references.LINK_SESSION_KEY
import com.dynokore.gst.access.adapters.persistence.jooq.tables.references.VERIFICATION_KEY
import com.dynokore.gst.access.adapters.token.SigningKeySlots
import com.dynokore.gst.access.adapters.token.SlotKey
import com.dynokore.gst.access.application.operatorsession.OperatorKeyPublication
import com.dynokore.gst.access.application.token.SigningKeyUnavailable
import com.dynokore.gst.access.domain.revocation.KeyUse
import com.dynokore.gst.access.domain.revocation.VerificationKey
import com.dynokore.platform.outboxandqueue.UuidV7
import com.dynokore.platform.tenancykernel.PlatformTenantBinding
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * INV-Q-16473 A: the verification-key rows and the outbox record of OperatorSessionKeysChanged are written in one
 * platform-bound transaction, so a key is published (committed) before its first signing. A kid already stored keeps
 * its row; a candidate whose kid is stored under another use is refused. When any row was new, the event carries the
 * keys still valid, machine keys included, since a replica replaces both sets from one event; at most
 * [OperatorSessionKeysChangedOutbox.MAX_KEYS] of them, in the order of behaviour 24 (b) of INV-REQ-1101.
 * The first candidate is the key being signed with.
 */
@Suppress("LongParameterList") // one collaborator per port of the publication transaction
class JooqOperatorKeyPublication(
    private val dsl: DSLContext,
    private val tenants: PlatformTenantBinding,
    private val tx: TransactionRunner,
    private val outbox: OperatorSessionKeysChangedOutbox,
    private val actor: String,
    private val slots: SigningKeySlots,
    private val ids: UuidV7 = UuidV7(),
) : OperatorKeyPublication {
    override fun publish(candidates: List<VerificationKey>): List<VerificationKey> {
        // the stored rows are returned: a kid stored earlier keeps its original validity window
        return publishItems(candidates.map(PublishedKey::of)).map {
            VerificationKey(it.kid, it.alg, it.publicKey, it.validFrom, it.validUntil, KeyUse.valueOf(it.use))
        }
    }

    /**
     * The link-session keys (use `LINK_SESSION`, INV-T-17805) through the same transaction: their public parts are
     * stored in `access.link_session_key` and the event carries them with the machine and operator-session keys.
     */
    fun publishLinkSessionKeys(candidates: List<PublishedKey>): List<PublishedKey> =
        publishItems(
            candidates.onEach { require(it.use == LINK_SESSION) { "a link-session key has use LINK_SESSION" } },
        )

    /**
     * One transaction under one blocking advisory lock of its own, taken before any row is read, so a later record
     * never omits a key committed before it. The valid keys take their effective validUntil from the recorded facts
     * and the first six of the order of behaviour 24 (b) are published, with the six slots as read now. The key of a
     * next slot that the selection leaves out is not stored while it is not yet stored; it is not returned. No fact
     * is written here.
     */
    private fun publishItems(candidates: List<PublishedKey>): List<PublishedKey> = publishLocked(candidates, null)

    /**
     * The periodic run of behaviour 24 (b) and (c): publishes the current and the next key of every use as the six
     * slots read now, through the same transaction and lock as a signing path. Only this path records facts.
     * [windows] gives, by use, how long a key published now stays valid, as the signing paths compute it.
     */
    fun publishPeriodic(
        now: Instant,
        windows: Map<String, Duration>,
    ) {
        publishLocked(emptyList(), PeriodicRun(now, windows))
    }

    private class PeriodicRun(
        val now: Instant,
        val windows: Map<String, Duration>,
    ) {
        fun candidates(slots: List<SlotKey>): List<PublishedKey> =
            slots.map {
                val window = windows.getValue(it.use)
                PublishedKey(it.kid, it.use, it.alg, it.publicKey, now, now.plus(window))
            }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun publishLocked(
        given: List<PublishedKey>,
        periodic: PeriodicRun?,
    ): List<PublishedKey> =
        tenants.bindPlatform(actor) {
            tx.inTransaction {
                val lock = DSL.function(DSL.name("pg_advisory_xact_lock"), SQLDataType.OTHER, DSL.inline(LOCK_KEY))
                dsl.select(lock).fetch()
                val rows = storedKeys()
                refuseSharedKid(rows)
                val slotKeys = slots.read()
                val candidates = periodic?.candidates(slotKeys) ?: given
                refuseOtherUse(candidates, rows)
                val read = SigningKeyFacts.read(dsl)
                val now = periodic?.now ?: candidates.maxOf { it.validFrom }
                val signing = if (periodic == null) candidates.first() else null
                if (signing != null) refuseRetiredSigning(signing, read, now)
                val facts =
                    if (periodic ==
                        null
                    ) {
                        read
                    } else {
                        SigningKeyFactRecorder(dsl, ids).record(slotKeys, rows, read, now)
                    }
                val storedKids = rows.map { it.kid }.toSet()
                val pool = rows + candidates.filter { it.kid !in storedKids }.distinctBy { it.kid }
                val valid = pool.map { facts.effective(it) }.filter { it.validUntil.isAfter(now) }
                val ordered = SigningKeyOrder.of(valid, facts, slotKeys, signing?.kid)
                val selected = ordered.take(OperatorSessionKeysChangedOutbox.MAX_KEYS)
                ordered.drop(selected.size).forEach {
                    log.error("key {} of use {} is left out of the key feed: over six valid keys", it.kid, it.use)
                }
                val selectedKids = selected.map { it.kid }.toSet()
                val inserted =
                    candidates.filter { it.kid !in storedKids && it.kid in selectedKids }.sumOf { insert(it) }
                // the record carries the values as stored (the database keeps microseconds), as the rows read back
                val stored = if (inserted > 0) storedKeys().associateBy { it.kid } else emptyMap()
                val feed = selected.map { key -> stored[key.kid]?.let { facts.effective(it) } ?: key }
                if (feed.isNotEmpty() && (inserted > 0 || !lastPublishedCarries(feed))) outbox.publishAll(feed)
                candidates
                    .filter { it.kid in storedKids || it.kid in selectedKids }
                    .map { c -> rows.firstOrNull { it.kid == c.kid } ?: c }
            }
        }

    private fun refuseOtherUse(
        candidates: List<PublishedKey>,
        rows: List<PublishedKey>,
    ) = candidates.forEach { candidate ->
        if (rows.any { it.kid == candidate.kid && it.use != candidate.use }) {
            log.error("key publication refused: kid {} is stored under two uses", candidate.kid)
            throw SigningKeyUnavailable("the key ${candidate.kid} is stored under another use")
        }
    }

    /** Behaviour 24 (c): a key signs nothing 15 minutes or more after its retirement time. */
    private fun refuseRetiredSigning(
        signing: PublishedKey,
        facts: SigningKeyFacts,
        now: Instant,
    ) {
        val retired = facts.retired[signing.kid]
        if (retired != null && !now.isBefore(retired.plus(SigningKeyRetirement.SIGNING_REFUSAL))) {
            log.error("signing refused: key {} was retired at {}", signing.kid, retired)
            throw SigningKeyUnavailable("the key ${signing.kid} is retired and signs nothing")
        }
    }

    private fun insert(candidate: PublishedKey): Int =
        if (candidate.use == LINK_SESSION) {
            dsl
                .insertInto(LINK_SESSION_KEY)
                .set(LINK_SESSION_KEY.ID, ids.next(candidate.validFrom))
                .set(LINK_SESSION_KEY.KID, candidate.kid)
                .set(LINK_SESSION_KEY.ALG, candidate.alg)
                .set(LINK_SESSION_KEY.PUBLIC_KEY, candidate.publicKey)
                .set(LINK_SESSION_KEY.VALID_FROM, candidate.validFrom.atOffset(ZoneOffset.UTC))
                .set(LINK_SESSION_KEY.VALID_UNTIL, candidate.validUntil.atOffset(ZoneOffset.UTC))
                .onConflictDoNothing()
                .execute()
        } else {
            dsl
                .insertInto(VERIFICATION_KEY)
                .set(VERIFICATION_KEY.ID, ids.next(candidate.validFrom))
                .set(VERIFICATION_KEY.KID, candidate.kid)
                .set(VERIFICATION_KEY.ALG, candidate.alg)
                .set(VERIFICATION_KEY.PUBLIC_KEY, candidate.publicKey)
                .set(VERIFICATION_KEY.USE, candidate.use)
                .set(VERIFICATION_KEY.VALID_FROM, candidate.validFrom.atOffset(ZoneOffset.UTC))
                .set(VERIFICATION_KEY.VALID_UNTIL, candidate.validUntil.atOffset(ZoneOffset.UTC))
                .onConflictDoNothing()
                .execute()
        }

    /** NIST SP 800-57: a kid names one key of one use. The rows are rolled back and nothing is emitted. */
    private fun refuseSharedKid(rows: List<PublishedKey>) {
        val shared = rows.groupBy { it.kid }.filterValues { items -> items.map { it.use }.distinct().size > 1 }.keys
        if (shared.isNotEmpty()) {
            log.error("key publication refused: kid {} is stored under two uses", shared.sorted())
            throw SigningKeyUnavailable("a key id is stored under two uses")
        }
    }

    private fun storedKeys(): List<PublishedKey> =
        dsl
            .selectFrom(VERIFICATION_KEY)
            .fetch()
            .map {
                PublishedKey(
                    it.kid.column("kid"),
                    KeyUse.valueOf(it.use.column("use")).name,
                    it.alg.column("alg"),
                    it.publicKey.column("publicKey"),
                    it.validFrom.column("validFrom").toInstant(),
                    it.validUntil.column("validUntil").toInstant(),
                )
            }.plus(
                dsl.selectFrom(LINK_SESSION_KEY).fetch().map {
                    PublishedKey(
                        it.kid.column("kid"),
                        LINK_SESSION,
                        it.alg.column("alg"),
                        it.publicKey.column("publicKey"),
                        it.validFrom.column("validFrom").toInstant(),
                        it.validUntil.column("validUntil").toInstant(),
                    )
                },
            ).sortedBy { it.kid }

    private companion object {
        const val LINK_SESSION = "LINK_SESSION"

        /** The key of the one advisory transaction lock of key publication ("keypub" in ASCII). */
        const val LOCK_KEY = 0x6b6579707562L
        private val log = LoggerFactory.getLogger(JooqOperatorKeyPublication::class.java)
    }

    private fun lastPublishedCarries(valid: List<PublishedKey>): Boolean {
        val last =
            dsl
                .select(DSL.field(DSL.name("data"), SQLDataType.JSONB))
                .from(DSL.table(DSL.name("access", "outbox")))
                .where(DSL.field(DSL.name("type"), SQLDataType.CLOB).eq(OperatorSessionKeysChangedOutbox.EVENT_TYPE))
                .orderBy(DSL.field(DSL.name("seq"), SQLDataType.BIGINT).desc())
                .limit(1)
                .fetchOne(0, org.jooq.JSONB::class.java)
                ?.data()
        return last != null && outbox.carriesAll(last, valid)
    }
}

/** The writer of the facts of behaviour 24 (c), used by the periodic run only, inside its locked transaction. */
class SigningKeyFactRecorder(
    private val dsl: DSLContext,
    private val ids: UuidV7,
) {
    /**
     * Behaviour 24 (c), written by the periodic run only. A key of a current slot gets its FIRST_CURRENT fact once. A
     * stored key is retired when it has a first-current fact, sits in no slot of its use, a key of a current slot of
     * its use became current after it, and it has been published at least [SigningKeyRetirement.MIN_PUBLISHED_AGE];
     * absence from the slots alone never retires, so a replica that still reads earlier slots retires nothing newer.
     */
    fun record(
        slotKeys: List<SlotKey>,
        rows: List<PublishedKey>,
        facts: SigningKeyFacts,
        now: Instant,
    ): SigningKeyFacts {
        val first = facts.firstCurrent.toMutableMap()
        slotKeys.filter { !it.next && it.kid !in first }.forEach {
            insertFact(it.kid, SigningKeyFacts.FIRST_CURRENT, now)
            first[it.kid] = now
        }
        val retired = facts.retired.toMutableMap()
        rows.filter { it.kid !in retired }.forEach { row ->
            val since = first[row.kid]
            val inSlot = slotKeys.any { it.use == row.use && it.kid == row.kid }
            val replaced =
                since != null && slotKeys.any { !it.next && it.use == row.use && first.getValue(it.kid).isAfter(since) }
            val aged = !now.isBefore(row.validFrom.plus(SigningKeyRetirement.MIN_PUBLISHED_AGE))
            if (!inSlot && replaced && aged) {
                insertFact(row.kid, SigningKeyFacts.RETIRED, now)
                retired[row.kid] = now
            }
        }
        return SigningKeyFacts(first, retired)
    }

    private fun insertFact(
        kid: String,
        fact: String,
        at: Instant,
    ) {
        dsl
            .insertInto(DSL.table(DSL.name("access", "signing_key_fact")))
            .set(DSL.field(DSL.name("id"), SQLDataType.UUID), ids.next(at))
            .set(DSL.field(DSL.name("kid"), SQLDataType.CLOB), kid)
            .set(DSL.field(DSL.name("fact"), SQLDataType.CLOB), fact)
            .set(DSL.field(DSL.name("fact_at"), SQLDataType.TIMESTAMPWITHTIMEZONE), at.atOffset(ZoneOffset.UTC))
            .onConflictDoNothing()
            .execute()
    }
}

/** Behaviour 24 (c) times: how long a retired key stays valid for verification, and when it stops signing. */
object SigningKeyRetirement {
    val OVERLAP: Duration = Duration.ofMinutes(30)
    val SIGNING_REFUSAL: Duration = Duration.ofMinutes(15)

    /** The minimum published age of a key that may be recorded as retired. */
    val MIN_PUBLISHED_AGE: Duration = Duration.ofMinutes(15)
}

/** The recorded facts of behaviour 24 (c), by kid. They are read here; only the periodic run records them. */
class SigningKeyFacts(
    val firstCurrent: Map<String, Instant>,
    val retired: Map<String, Instant>,
) {
    /** The key with the earlier of its own validUntil and the retirement time plus the overlap; rows are unchanged. */
    fun effective(key: PublishedKey): PublishedKey {
        val limit = retired[key.kid]?.plus(SigningKeyRetirement.OVERLAP) ?: return key
        return if (limit.isBefore(key.validUntil)) key.copy(validUntil = limit) else key
    }

    companion object {
        const val FIRST_CURRENT = "FIRST_CURRENT"
        const val RETIRED = "RETIRED"

        fun read(dsl: DSLContext): SigningKeyFacts {
            val fact = DSL.field(DSL.name("fact"), SQLDataType.CLOB)
            val at = DSL.field(DSL.name("fact_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)
            val kid = DSL.field(DSL.name("kid"), SQLDataType.CLOB)
            val rows = dsl.select(kid, fact, at).from(DSL.table(DSL.name("access", "signing_key_fact"))).fetch()

            fun of(name: String) =
                rows.filter { it.get(fact) == name }.associate { it.get(kid)!! to it.get(at)!!.toInstant() }
            return SigningKeyFacts(of(FIRST_CURRENT), of(RETIRED))
        }
    }
}

/** The groups of the order of behaviour 24 (b), items (1) to (6), in rank order. */
private enum class KeyRank { SIGNING, CURRENT_SLOT, FIRST_CURRENT, RETIRED, NEXT_SLOT, OTHER }

/** The order of behaviour 24 (b); the first six are the key feed. Equal times are ordered by kid. */
object SigningKeyOrder {
    fun of(
        keys: List<PublishedKey>,
        facts: SigningKeyFacts,
        slots: List<SlotKey>,
        signingKid: String?,
    ): List<PublishedKey> {
        fun rank(key: PublishedKey) = rankOf(key, facts, slots, signingKid)

        fun useIndex(key: PublishedKey) = SigningKeySlots.USE_ORDER.indexOf(key.use)

        fun time(key: PublishedKey): Instant =
            when (rank(key)) {
                KeyRank.FIRST_CURRENT -> facts.firstCurrent.getValue(key.kid)
                KeyRank.RETIRED -> facts.retired.getValue(key.kid)
                else -> key.validFrom
            }
        val inGroup =
            Comparator<PublishedKey> { a, b ->
                when (rank(a)) {
                    KeyRank.CURRENT_SLOT, KeyRank.NEXT_SLOT -> useIndex(a).compareTo(useIndex(b))
                    KeyRank.SIGNING -> 0
                    else -> time(b).compareTo(time(a))
                }
            }
        return keys.sortedWith(compareBy<PublishedKey> { rank(it) }.then(inGroup).thenBy { it.kid })
    }

    private fun rankOf(
        key: PublishedKey,
        facts: SigningKeyFacts,
        slots: List<SlotKey>,
        signingKid: String?,
    ): KeyRank =
        when {
            key.kid == signingKid -> KeyRank.SIGNING
            slots.any { !it.next && it.kid == key.kid } -> KeyRank.CURRENT_SLOT
            key.kid in facts.firstCurrent && key.kid !in facts.retired -> KeyRank.FIRST_CURRENT
            key.kid in facts.firstCurrent -> KeyRank.RETIRED
            slots.any { it.next && it.kid == key.kid } -> KeyRank.NEXT_SLOT
            else -> KeyRank.OTHER
        }
}
