package com.dynokore.gst.payload.adapters.preissuance

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.SignedBindings
import com.dynokore.gst.payload.application.apcheck.ApCheckSelection
import com.dynokore.platform.configresolver.DeploymentForm
import com.dynokore.platform.configresolver.JdbcPolicyReader
import com.dynokore.platform.configresolver.OptionSpec
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.configresolver.PolicyScope
import com.dynokore.platform.configresolver.PolicySource
import com.dynokore.platform.configresolver.ResolvedSetting
import com.dynokore.platform.configresolver.ScopeLevel
import com.dynokore.platform.configresolver.SelectedOption
import com.dynokore.platform.configresolver.StoredValueNotInCatalogue
import com.dynokore.platform.configresolver.Strictness
import com.dynokore.platform.configresolver.VariationPointCatalogue
import com.dynokore.platform.configresolver.VariationPointDefinition
import com.dynokore.platform.configresolver.VariationPointKey
import com.dynokore.platform.configresolver.VpClass
import com.dynokore.platform.configresolver.VpStatus
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/** INV-AC-31576: the VP-50 selection over the real JdbcPolicyReader and the service's config tables. */
class ConfigApCheckSelectionSourceTest {
    private val entity = "E-31576"
    private val connection = "C-31576"
    private val day = LocalDate.of(2026, 12, 1)

    /**
     * VP-50 as platform-contracts' catalogue states it (scopes AP_CONNECTION and ENTITY, default SYSTEM_EVERY_PATH,
     * LOOSER RELY_ON_AP_CHECK). product-runtime's binding of the generated catalogue is not on this module's class
     * path, so the one row this test reads is written out here.
     */
    private val catalogue =
        VariationPointCatalogue { key ->
            if (key != VariationPointKey("VP-50")) {
                null
            } else {
                VariationPointDefinition(
                    key = key,
                    vpClass = VpClass.CONTROL,
                    modifiers = emptySet(),
                    status = VpStatus.AVAILABLE,
                    scopeLevels = setOf(ScopeLevel.AP_CONNECTION, ScopeLevel.ENTITY),
                    setPermission = "vp-50.set",
                    options =
                        listOf(
                            OptionSpec("SYSTEM_EVERY_PATH", Strictness.DEFAULT),
                            OptionSpec("RELY_ON_AP_CHECK", Strictness.LOOSER),
                        ),
                )
            }
        }

    private fun store(
        tenant: UUID,
        level: String,
        scopeId: String,
        keys: String,
    ) = PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
        c.autoCommit = false
        SignedBindings.bind(c, tenant)
        c
            .prepareStatement(
                "insert into payload.config_setting (id, tenant_id, entity_id, vp_key, scope_level, scope_id, " +
                    "option_keys, option_values, source, effective_from, set_by, reason, recorded_at) values " +
                    "(?, ?, ?, 'VP-50', ?, ?, $keys, null, 'OVERRIDE', ?, 'user-1', 'a reason', now())",
            ).use {
                it.setObject(1, UUID.randomUUID())
                it.setObject(2, tenant)
                it.setString(3, entity)
                it.setString(4, level)
                it.setString(5, scopeId)
                it.setObject(6, day.minusDays(1))
                it.executeUpdate()
            }
        c.commit()
    }

    private fun read(tenant: UUID): ApCheckSelection =
        PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
            c.autoCommit = false
            SignedBindings.bind(c, tenant)
            val reader = JdbcPolicyReader(DSL.using(c, SQLDialect.POSTGRES), catalogue, DeploymentForm.SAAS, "payload")
            ConfigApCheckSelectionSource(reader) { TenantId(tenant) }.selectionOf(entity, connection, day)
        }

    private val rely = ApCheckSelection.Set("RELY_ON_AP_CHECK")
    private val system = ApCheckSelection.Set("SYSTEM_EVERY_PATH")

    @Test
    fun `INV-AC-31576 a value at connection scope is read`() {
        val t = UUID.randomUUID()
        store(t, "AP_CONNECTION", connection, "array['RELY_ON_AP_CHECK']")
        read(t) shouldBe rely
    }

    @Test
    fun `INV-AC-31576 a value at entity scope only is returned for a connection of the entity`() {
        val t = UUID.randomUUID()
        store(t, "ENTITY", entity, "array['RELY_ON_AP_CHECK']")
        read(t) shouldBe rely
    }

    @Test
    fun `INV-AC-31576 the connection scope wins over the entity scope`() {
        val t = UUID.randomUUID()
        store(t, "ENTITY", entity, "array['RELY_ON_AP_CHECK']")
        store(t, "AP_CONNECTION", connection, "array['SYSTEM_EVERY_PATH']")
        read(t) shouldBe system
    }

    @Test
    fun `INV-AC-31576 nothing set gives the catalogue default SYSTEM_EVERY_PATH`() {
        read(UUID.randomUUID()) shouldBe system
    }

    @Test
    fun `INV-AC-31576 two selected keys are unusable`() {
        val t = UUID.randomUUID()
        store(t, "AP_CONNECTION", connection, "array['RELY_ON_AP_CHECK','SYSTEM_EVERY_PATH']")
        read(t) shouldBe ApCheckSelection.Unusable
    }

    @Test
    fun `INV-AC-31576 a stored key outside the catalogue throws in the real reader and is not caught`() {
        val t = UUID.randomUUID()
        store(t, "AP_CONNECTION", connection, "array['SOMETHING_ELSE']")
        shouldThrow<StoredValueNotInCatalogue> { read(t) }
    }

    @Test
    fun `INV-AC-31576 a key other than the two catalogue options answered by the reader is unusable`() {
        val reader = answering("SOMETHING_ELSE")
        ConfigApCheckSelectionSource(reader) { TenantId(UUID.randomUUID()) }
            .selectionOf(entity, connection, day) shouldBe ApCheckSelection.Unusable
    }

    @Test
    fun `INV-AC-31576 a lower-case look-alike of an option key is unusable`() {
        val reader = answering("relY_on_ap_check")
        ConfigApCheckSelectionSource(reader) { TenantId(UUID.randomUUID()) }
            .selectionOf(entity, connection, day) shouldBe ApCheckSelection.Unusable
    }

    private fun answering(vararg keys: String) =
        object : PolicyReader {
            override fun resolve(
                key: VariationPointKey,
                scope: PolicyScope,
                at: LocalDate,
            ) = ResolvedSetting(key, at, keys.map { SelectedOption(it) }, PolicySource.CatalogueDefault)
        }

    @Test
    fun `INV-AC-31576 an exception of the reader is not caught in the source`() {
        val failing =
            object : PolicyReader {
                override fun resolve(
                    key: VariationPointKey,
                    scope: PolicyScope,
                    at: LocalDate,
                ): ResolvedSetting = throw IllegalStateException("reader down")
            }
        val failure =
            shouldThrow<IllegalStateException> {
                ConfigApCheckSelectionSource(
                    failing,
                ) { TenantId(UUID.randomUUID()) }.selectionOf(entity, connection, day)
            }
        failure.message shouldBe "reader down"
    }

    @Test
    fun `INV-AC-31576 the date and VP-50 are passed to the reader`() {
        val seen = mutableListOf<Triple<VariationPointKey, String?, LocalDate>>()
        val spy =
            object : PolicyReader {
                override fun resolve(
                    key: VariationPointKey,
                    scope: PolicyScope,
                    at: LocalDate,
                ): ResolvedSetting {
                    seen += Triple(key, scope.entity, at)
                    return ResolvedSetting(
                        key,
                        at,
                        listOf(SelectedOption("SYSTEM_EVERY_PATH")),
                        PolicySource.CatalogueDefault,
                    )
                }
            }
        ConfigApCheckSelectionSource(spy) { TenantId(UUID.randomUUID()) }.selectionOf(entity, connection, day)
        seen.single() shouldBe Triple(VariationPointKey("VP-50"), entity, day)
    }
}
