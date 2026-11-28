package com.dynokore.gst.transport.bootstrap

import com.dynokore.gst.transport.adapters.ap.RegistryPackageSender
import com.dynokore.gst.transport.adapters.persistence.JooqPackageLog
import com.dynokore.gst.transport.application.AccessPointAdapters
import com.dynokore.gst.transport.application.AttemptLog
import com.dynokore.gst.transport.application.EntityAdapterAssignments
import com.dynokore.gst.transport.application.PackageLog
import com.dynokore.gst.transport.application.PackageSender
import com.dynokore.gst.transport.application.SubmitPackage
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/** TPL-18: the package send of `submitPackage` (INV-REQ-424), over the same adapters as `submitPayload`. */
@Configuration(proxyBeanMethods = false)
class PackageConfiguration {
    @Bean
    fun packageLog(
        dsl: DSLContext,
        runner: TransactionRunner,
        tenants: TenantContext,
    ): PackageLog = JooqPackageLog(dsl, runner, tenants)

    @Bean
    fun packageSender(adapters: AccessPointAdapters): PackageSender = RegistryPackageSender(adapters)

    /** A claim without an outcome is stale once it is older than twice the time one AP call may take. */
    @Bean
    @Suppress("LongParameterList") // one collaborator per constructor parameter of the use case
    fun submitPackage(
        attempts: AttemptLog,
        assignments: EntityAdapterAssignments,
        sender: PackageSender,
        packages: PackageLog,
        clock: Clock,
        properties: ApProperties,
    ): SubmitPackage =
        SubmitPackage(attempts, assignments, sender, packages, clock, properties.timeout.multipliedBy(STALE_TIMEOUTS))

    private companion object {
        const val STALE_TIMEOUTS = 2L
    }
}
