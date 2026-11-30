package com.dynokore.gst.access.bootstrap

import com.dynokore.platform.serviceruntime.migration.MigrationRunner

/** The one variable that carries the deployment operators of a private installation (INV-REQ-862 behaviour 6 (b)). */
const val INSTALLATION_OPERATORS_VARIABLE = "ACCESS_INSTALLATION_OPERATORS"

/**
 * The entry point of the access-svc migration Job (INV-T-29919). An uncaught failure of either step ends the process
 * with a non-zero status, which fails the Job and so the release.
 */
fun main(args: Array<String>) {
    runAccessMigrationJob(args, System.getenv())
}

/**
 * Runs service-runtime's [MigrationRunner] with [args] and, after a successful run and only when
 * [INSTALLATION_OPERATORS_VARIABLE] is present in [environment], the operator step of INV-REQ-862 behaviour 6 (c) and
 * (d). An absent variable creates and revokes nothing; a present one, even an empty text, is input of the step.
 */
fun runAccessMigrationJob(
    args: Array<String>,
    environment: Map<String, String>,
) {
    @Suppress("SpreadOperator") // run takes only a vararg; INV-Q-4629, INV-Q-7495 (CS-50)
    MigrationRunner.run(*args).close()
    environment[INSTALLATION_OPERATORS_VARIABLE]?.let { InstallationOperatorsStep.run(args, it) }
}
