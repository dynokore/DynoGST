package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.adapters.packs.JooqMdePackReplica
import com.dynokore.gst.payload.adapters.projection.MdePackOffNetworkPrefix
import com.dynokore.gst.payload.application.build.BuiltPayloadRecord
import com.dynokore.gst.payload.application.build.PayloadProjector
import com.dynokore.gst.payload.application.build.RecordedProjectorSource

/**
 * A [PintSgPayloadProjector] bound to the recorded inputs of a build (INV-AC-26170): the family is the recorded one and
 * the one pack read answers the contents of exactly (recorded identifier, recorded version), never the active pack.
 * It answers null when that staged row is absent.
 */
class RecordedPackProjectorSource(
    private val replica: JooqMdePackReplica,
) : RecordedProjectorSource {
    override fun projectorFor(record: BuiltPayloadRecord): PayloadProjector? {
        val contents = replica.contentsOf(record.mdePackIdentifier, record.mdePackVersion) ?: return null
        val read =
            ActivePackRead(
                record.mdePackIdentifier,
                record.mdePackVersion,
                MdePackOffNetworkPrefix(contents),
                contents,
            )
        return PintSgPayloadProjector({ record.specificationFamily }, { read })
    }
}
