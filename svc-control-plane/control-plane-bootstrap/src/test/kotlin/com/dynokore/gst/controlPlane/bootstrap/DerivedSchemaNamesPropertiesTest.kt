package com.dynokore.gst.controlPlane.bootstrap

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.core.io.ClassPathResource
import java.util.Properties

/**
 * INV-AC-30407: the real application.yaml names the schema and the roles that platform-release provisioning derives
 * from the service id control-plane-svc.
 */
class DerivedSchemaNamesPropertiesTest {
    private val properties: Properties =
        checkNotNull(
            YamlPropertiesFactoryBean().apply { setResources(ClassPathResource("application.yaml")) }.getObject(),
        )

    @Test
    fun `INV-AC-30407 the application file names the derived schema, logins and credential`() {
        val expected =
            mapOf(
                "spring.datasource.username" to "control_plane_runtime",
                "spring.flyway.schemas" to "control_plane",
                "spring.flyway.default-schema" to "control_plane",
                "service-runtime.modules.schema" to "control_plane",
                "service-runtime.idempotency.schema" to "control_plane",
                "spring.flyway.user" to "control_plane_migrate",
                "service-runtime.datasource.credential" to "db/control_plane_runtime",
            )

        expected.keys.associateWith { properties.getProperty(it) } shouldBe expected
    }

    @Test
    fun `INV-AC-30407 every platform-scoped table is in the schema control_plane and none is added or lost`() {
        val entries =
            properties
                .stringPropertyNames()
                .filter { it.startsWith("inv.tenancy.platform-scoped-tables") }
                .map { properties.getProperty(it) }

        entries.shouldNotBeEmpty()
        entries.filterNot { it.startsWith(PREFIX) } shouldBe emptyList()
        entries.map { it.removePrefix(PREFIX) }.toSet() shouldBe TABLES
    }

    private companion object {
        const val PREFIX = "control_plane."

        /** The names after the schema prefix at svc-control-plane 24cb80662e54a36e926f6e023491db432f83f65c. */
        val TABLES =
            setOf(
                "pack_version",
                "pack_author",
                "signing_record",
                "pack_staging_record",
                "pack_release",
                "pack_feed_index",
                "plan_version",
                "qualification",
                "region",
                "region_statement",
                "tenant_provisioning_request",
                "licence",
                "release_train",
                "support_window",
                "pack_release_record",
                "accreditation_record",
                "gate_run",
                "accreditation_task",
                "accreditation_step_pending",
                "first_invitation_reissue",
                "tenant_schedule",
                "write_installation_setting",
                "config_purge_tenant",
            )
    }
}
