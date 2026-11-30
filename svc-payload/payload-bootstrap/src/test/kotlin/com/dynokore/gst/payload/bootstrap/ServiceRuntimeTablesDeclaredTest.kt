package com.dynokore.gst.payload.bootstrap

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

/**
 * INV-AC-30304 (INV-T-30305): `inv.tenancy.platform-scoped-tables` of the real application.yaml is the two entries it
 * had on origin/main (payload.claim_due, payload.capability) plus the two sys-owned functions of config-resolver
 * (ConfigSchema.PURGE_TENANT, ConfigSchema.WRITE_INSTALLATION_SETTING), compared as a set of exact names.
 */
class ServiceRuntimeTablesDeclaredTest {
    @Test
    fun `INV-AC-30304 the declared platform-scoped tables are the four names as a set`() {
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
                "payload.claim_due",
                "payload.capability",
                "payload.config_purge_tenant",
                "payload.write_installation_setting",
            )
        declared.size shouldBe 4
    }
}
