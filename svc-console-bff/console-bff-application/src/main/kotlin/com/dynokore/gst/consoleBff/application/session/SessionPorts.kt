package com.dynokore.gst.consoleBff.application.session

import com.dynokore.gst.consoleBff.domain.session.SessionPolicy
import java.time.Instant
import java.time.LocalDate

/** What access-svc says the operator may see: `MASKED` unless an approved elevation exists (INV-REQ-862 b1-b3). */
enum class ContentMode { MASKED, ELEVATED }

/**
 * The operator session held in the row of a console session (INV-AC-23363). [token] is a bearer credential: it is
 * never logged and [toString] redacts it.
 */
data class OperatorSession(
    val tenantId: String,
    val token: String,
    val expiresAt: Instant,
    val contentMode: ContentMode,
) {
    override fun toString(): String = "OperatorSession(tenantId=$tenantId, expiresAt=$expiresAt, token=<redacted>)"
}

/**
 * A stored session row. It holds the hash of the cookie value, never the value. [operator] is present only while
 * its `expiresAt` is after the read time.
 */
data class SessionRow(
    val hash: String,
    val principalId: String,
    val tenantId: String,
    val authorityVersionAtOpen: Long,
    val openedAt: Instant,
    val lastSeenAt: Instant,
    val operator: OperatorSession? = null,
)

/**
 * An end-user token of a console session with the tenant and subject it was issued for and its expiry (INV-AC-31674).
 * [token] is a bearer credential: it is never logged and [toString] redacts it.
 */
class StoredEndUserToken(
    val tenantId: String,
    val subject: String,
    val token: String,
    val expiresAt: Instant,
) {
    override fun toString(): String = "StoredEndUserToken(redacted)"
}

/** A sealing key: its id and 32 key bytes (AES-256). [toString] prints neither the bytes nor anything derived. */
class KeyRef(
    val id: String,
    val bytes: ByteArray,
) {
    override fun toString(): String = "KeyRef(id=$id, bytes=<redacted>)"
}

/**
 * The key source of the sealed end-user tokens. [current] seals new tokens; [byId] returns the key a stored row names,
 * or null when that key is no longer offered (the row then reads as absent).
 */
interface EndUserTokenKeys {
    fun current(): KeyRef

    fun byId(id: String): ByteArray?
}

interface SessionStore {
    fun find(hash: String): SessionRow?

    fun touch(
        hash: String,
        now: Instant,
    )

    fun delete(hash: String)

    /**
     * Sets the operator session of the console session [hash], replacing an earlier one, in one statement. Returns
     * false when no such console session exists.
     */
    fun attachOperatorSession(
        hash: String,
        operator: OperatorSession,
    ): Boolean

    /**
     * Stores [token] sealed in the row of the console session [sessionHash], replacing an earlier one. Returns false
     * when no such console session exists. A token whose sealed form exceeds the configured cap is refused with an
     * exception that does not carry the token, and nothing is stored.
     */
    fun putEndUserToken(
        sessionHash: String,
        token: StoredEndUserToken,
    ): Boolean

    /**
     * The stored end-user token of [sessionHash], only while `expiresAt` is after [now] and the sealed value, its key
     * id, its row and its tenant and subject are intact; otherwise null (fail closed).
     */
    fun endUserTokenOf(
        sessionHash: String,
        now: Instant,
    ): StoredEndUserToken?
}

enum class Standing { ACTIVE, REVOKED, UNKNOWN }

/** The live answer of the authority replica (INV-API-4001, INV-REQ-1214). */
interface PrincipalStanding {
    fun of(
        tenantId: String,
        principalId: String,
        authorityVersionAtOpen: Long,
    ): Standing
}

/**
 * The session timeouts in force for a tenant on a UTC calendar date (INV-REQ-25100). An exception is a store failure
 * to the resolver: the request is refused, never allowed with a default.
 */
fun interface TenantSessionPolicy {
    fun of(
        tenantId: String,
        at: LocalDate,
    ): SessionPolicy
}
