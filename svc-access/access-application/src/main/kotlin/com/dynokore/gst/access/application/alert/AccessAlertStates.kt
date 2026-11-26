package com.dynokore.gst.access.application.alert

import com.dynokore.gst.access.domain.grant.EntityRef

/** The settled state of the ACC-001 alert of an entity. */
enum class AlertState {
    RAISED,
    CLEARED,
}

/**
 * Called inside the command transaction each time ACC-001 opens or closes for an entity (INV-REQ-895); a failure
 * propagates, so the surrounding write rolls back.
 */
fun interface AccessAlertStates {
    fun settled(
        entity: EntityRef,
        state: AlertState,
    )

    companion object {
        /** Does nothing; the default of the constructor parameter until the wiring replaces it. */
        val NotWired: AccessAlertStates = AccessAlertStates { _, _ -> }
    }
}
