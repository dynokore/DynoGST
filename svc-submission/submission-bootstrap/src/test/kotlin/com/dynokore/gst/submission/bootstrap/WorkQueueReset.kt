package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.SubmissionDb

/**
 * Empties the work queue the database tests of this JVM share: every tenant, state, lane and consumer, a claim that is
 * not yet due for a new claim included (INV-AC-29793). It runs as the superuser because the runtime role is bound to
 * one tenant. It assumes that the tests of this module run one at a time.
 * Claiming and completing items cannot replace this delete: it never receives a claim that is not yet due.
 */
fun resetWorkQueue() {
    SubmissionDb.superuser().use { connection ->
        connection.prepareStatement("delete from submission.work_queue").use { it.executeUpdate() }
    }
}
