package com.dynokore.gst.payload.adapters.preissuance

import com.dynokore.gst.payload.application.apcheck.ApCheckSelection
import com.dynokore.gst.payload.application.apcheck.ApCheckSelectionSource
import com.dynokore.gst.payload.domain.WrongfulChargeCheck
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.configresolver.PolicyScope
import com.dynokore.platform.configresolver.VariationPointKey
import com.dynokore.platform.tenancykernel.TenantId
import java.time.LocalDate

/**
 * The VP-50 selection over the service's [PolicyReader] at the date of the draft, never the clock (INV-REQ-1351). The
 * resolution chain of the scope runs from the connection through the entity to the catalogue default, so a value stored
 * at entity scope only is returned for a connection of that entity. Exactly one key equal to a catalogue option is
 * [ApCheckSelection.Set]; two or more keys or any other key is [ApCheckSelection.Unusable]. A failure of the reader is
 * not caught here. [tenant] is the tenant bound to the call.
 */
class ConfigApCheckSelectionSource(
    private val policy: PolicyReader,
    private val tenant: () -> TenantId,
) : ApCheckSelectionSource {
    override fun selectionOf(
        entityRef: String,
        connectionRef: String,
        on: LocalDate,
    ): ApCheckSelection {
        val scope = PolicyScope.entity(tenant(), entityRef, apConnection = connectionRef)
        val keys = policy.resolve(KEY, scope, on).selected.map { it.key }
        val key = keys.singleOrNull()
        return if (key != null && key in OPTIONS) ApCheckSelection.Set(key) else ApCheckSelection.Unusable
    }

    private companion object {
        val KEY = VariationPointKey("VP-50")
        val OPTIONS = WrongfulChargeCheck.entries.mapTo(HashSet()) { it.name }
    }
}
