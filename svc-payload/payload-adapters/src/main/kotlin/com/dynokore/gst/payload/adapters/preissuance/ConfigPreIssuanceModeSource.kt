package com.dynokore.gst.payload.adapters.preissuance

import com.dynokore.gst.payload.application.preissuance.PreIssuanceModeSource
import com.dynokore.gst.payload.application.preissuance.PreIssuanceModeUnavailable
import com.dynokore.gst.payload.domain.PreIssuanceMode
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.configresolver.PolicyScope
import com.dynokore.platform.configresolver.SelectedOption
import com.dynokore.platform.configresolver.VariationPointKey
import com.dynokore.platform.tenancykernel.TenantId
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.LocalDate

/**
 * Reads VP-26 for the entity on the invoice date (INV-REQ-1287 behaviour 4 and 5), no clock. An empty selection
 * gives the published default ADVISORY (the resolver answers a catalogue default as one selected option). Two or
 * more selections, a key that is not exactly a [PreIssuanceMode] name, or a failed read throw
 * [PreIssuanceModeUnavailable] after logging the entity and the reason (NIST SP 800-53 SC-24, fail closed).
 */
class ConfigPreIssuanceModeSource(
    private val policy: PolicyReader,
    private val tenant: () -> TenantId,
) : PreIssuanceModeSource {
    override fun modeOf(
        entityRef: String,
        invoiceDate: LocalDate,
    ): PreIssuanceMode {
        val selected = read(entityRef, invoiceDate)
        return when (selected.size) {
            0 -> {
                PreIssuanceMode.ADVISORY
            }

            1 -> {
                val key = selected.single().key
                PreIssuanceMode.entries.firstOrNull { it.name == key }
                    ?: throw unavailable(entityRef, "unknown option key '$key'")
            }

            else -> {
                throw unavailable(entityRef, "${selected.size} options selected")
            }
        }
    }

    private fun read(
        entityRef: String,
        invoiceDate: LocalDate,
    ): List<SelectedOption> =
        try {
            policy.resolve(KEY, PolicyScope.entity(tenant(), entityRef), invoiceDate).selected
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            throw unavailable(entityRef, "the read of $KEY failed: ${e.javaClass.simpleName}", e)
        }

    private fun unavailable(
        entityRef: String,
        reason: String,
        cause: Throwable? = null,
    ): PreIssuanceModeUnavailable {
        log.error("pre-issuance mode unavailable for entity {}: {}", entityRef, reason)
        return PreIssuanceModeUnavailable(entityRef, reason, cause)
    }

    private companion object {
        val KEY = VariationPointKey("VP-26")
        val log: Logger = LoggerFactory.getLogger(ConfigPreIssuanceModeSource::class.java)
    }
}
