package com.dynokore.gst.submission.bootstrap

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

/**
 * INV-AC-30295 (INV-T-30296): `inv.tenancy.platform-scoped-tables` of the real application.yaml holds the seven
 * tenant-free objects it held before, plus the two sys-owned functions of config-resolver (`ConfigSchema.PURGE_TENANT`
 * and `ConfigSchema.WRITE_INSTALLATION_SETTING`, with the schema prefix).
 */
class ServiceRuntimeTablesDeclaredTest {
    @Test
    fun `INV-AC-30295 the declared platform-scoped tables are the seven before and the two config functions`() {
        val text =
            checkNotNull(javaClass.classLoader.getResourceAsStream("application.yaml")).use {
                it.readBytes().toString(Charsets.UTF_8)
            }
        val root = Yaml().load<Map<String, Any?>>(text)

        @Suppress("UNCHECKED_CAST")
        val tenancy = (root["inv"] as Map<String, Any?>)["tenancy"] as Map<String, Any?>
        val declared = tenancy["platform-scoped-tables"].toString().split(',').map { it.trim() }
        declared.size shouldBe declared.toSet().size
        declared.toSet() shouldBe
            setOf(
                "submission.claim_due",
                "submission.retry_due_tenants",
                "submission.waiting_tenants",
                "submission.compliance_tenants",
                "submission.measured_tenants",
                "submission.held_tenants",
                "submission.readiness_replay_tenants",
                "submission.config_purge_tenant",
                "submission.write_installation_setting",
            )
    }
}
