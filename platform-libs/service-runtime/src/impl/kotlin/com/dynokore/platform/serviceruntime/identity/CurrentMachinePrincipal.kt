package com.dynokore.platform.serviceruntime.identity

import com.dynokore.platform.serviceruntime.replica.Principal

/**
 * The verified machine principal the current request runs under (INV-REQ-587), bound by [MachineTokenFilter] for the
 * whole filter chain so the audit writer can add the calling system. Absent outside a verified machine request and
 * for work with no request behind it; a thread that is not the request thread does not see it.
 */
internal object CurrentMachinePrincipal {
    private val key: ScopedValue<Principal> = ScopedValue.newInstance()

    fun current(): Principal? = if (key.isBound) key.get() else null

    fun <T> callWith(
        principal: Principal,
        block: () -> T,
    ): T = ScopedValue.where(key, principal).call<T, RuntimeException>(block)
}
