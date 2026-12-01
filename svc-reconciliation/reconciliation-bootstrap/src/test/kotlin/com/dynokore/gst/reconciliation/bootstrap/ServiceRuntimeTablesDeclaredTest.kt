package com.dynokore.gst.reconciliation.bootstrap

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

/**
 * INV-AC-30313 (INV-T-30314): `inv.tenancy.platform-scoped-tables` of the real application.yaml is the claim function
 * of the queue plus the two sys-owned functions of config-resolver, compared as a set.
 */
class ServiceRuntimeTablesDeclaredTest {
    @Test
    fun `INV-AC-30313 the declared platform-scoped tables are the claim function and the two config functions`() {
        val text =
            checkNotNull(javaClass.classLoader.getResourceAsStream("application.yaml")).use {
                it.readBytes().toString(Charsets.UTF_8)
            }
        val root = Yaml().load<Map<String, Any?>>(text)

        @Suppress("UNCHECKED_CAST")
        val tenancy = (root["inv"] as Map<String, Any?>)["tenancy"] as Map<String, Any?>
        val declared = tenancy["platform-scoped-tables"].toString().split(',').map { it.trim() }
        declared.toSet() shouldBe
            setOf(
                "reconciliation.claim_due",
                "reconciliation.config_purge_tenant",
                "reconciliation.write_installation_setting",
            )
        declared.size shouldBe 3
    }
}
