package com.dynokore.gst.payload.application.apcheck

import com.dynokore.gst.payload.domain.WrongfulChargeCheck
import java.time.LocalDate

/**
 * Chooses who performs the wrongful GST charge check for a draft of an entity (VP-50, INV-REQ-1311 behavior 6 and 7).
 * The AP's check applies only when exactly one connection names the entity, the selection read for that connection at
 * the draft's date is exactly RELY_ON_AP_CHECK and the record of the AP's check exists for that connection. Every other
 * case, and any failure of the three ports, gives the System's check (fail-safe default, NIST SP 800-53 SC-5): nothing
 * is rethrown, and the entity reference and the reason are logged.
 */
class ApCheckSelector(
    private val connections: EntityConnections,
    private val source: ApCheckSelectionSource,
    private val records: ApCheckRecordStore,
    private val log: (entityRef: String, reason: String) -> Unit = ::logToSystemLogger,
) {
    @Suppress("TooGenericExceptionCaught") // every failure of a port gives the System's check (INV-AC-31575)
    fun optionOf(
        entityRef: String,
        on: LocalDate,
    ): String =
        try {
            decide(entityRef, on)
        } catch (e: Exception) {
            log(entityRef, "a port failed: ${e::class.simpleName}: ${e.message}")
            SYSTEM
        }

    private fun decide(
        entityRef: String,
        on: LocalDate,
    ): String {
        val named = connections.connectionsOf(entityRef)
        val connection = named.singleOrNull()
        val relies =
            connection != null &&
                source.selectionOf(entityRef, connection, on) == ApCheckSelection.Set(RELY) &&
                records.find(entityRef, connection) != null
        if (!relies) log(entityRef, "the System's check applies: ${named.size} connection(s) name the entity")
        return if (relies) RELY else SYSTEM
    }

    private companion object {
        val SYSTEM = WrongfulChargeCheck.SYSTEM_EVERY_PATH.name
        val RELY = WrongfulChargeCheck.RELY_ON_AP_CHECK.name

        private val logger = System.getLogger(ApCheckSelector::class.java.name)

        fun logToSystemLogger(
            entityRef: String,
            reason: String,
        ) = logger.log(System.Logger.Level.WARNING, "VP-50 selection for entity {0}: {1}", entityRef, reason)
    }
}
