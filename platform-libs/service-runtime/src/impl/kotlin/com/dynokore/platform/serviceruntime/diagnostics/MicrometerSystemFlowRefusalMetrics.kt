package com.dynokore.platform.serviceruntime.diagnostics

import io.micrometer.core.instrument.MeterRegistry

/**
 * Exports the refused system-flow calls as one Micrometer counter, `gst_system_flow_refused_total`, tagged by exactly
 * `caller_service`, `operation` and `reason` (INV-AC-24994). A null caller is `unknown`, a null operation `unmatched`.
 */
class MicrometerSystemFlowRefusalMetrics(
    private val meterRegistry: MeterRegistry,
) : SystemFlowRefusalMetrics {
    override fun refused(
        callerService: String?,
        operation: String?,
        reason: SystemFlowRefusalMetrics.Reason,
    ) {
        meterRegistry
            .counter(
                METER_NAME,
                "caller_service",
                callerService ?: SystemFlowRefusalMetrics.UNKNOWN_CALLER,
                "operation",
                operation ?: SystemFlowRefusalMetrics.UNMATCHED_OPERATION,
                "reason",
                reason.tag,
            ).increment()
    }

    companion object {
        const val METER_NAME = "gst_system_flow_refused_total"
    }
}
