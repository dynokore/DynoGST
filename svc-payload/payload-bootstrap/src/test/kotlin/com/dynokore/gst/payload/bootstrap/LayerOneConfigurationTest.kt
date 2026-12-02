package com.dynokore.gst.payload.bootstrap

import com.dynokore.gst.payload.adapters.build.ActiveRulePacks
import com.dynokore.gst.payload.adapters.build.SchematronLayerOneCheck
import com.dynokore.gst.payload.adapters.packs.JooqRulePackReplica
import com.dynokore.gst.payload.adapters.packs.ReplicaPack
import com.dynokore.gst.payload.adapters.packs.RulePackEventsHandler
import com.dynokore.gst.payload.adapters.schematron.CompiledPackCache
import com.dynokore.gst.payload.application.build.BuildPayload
import com.dynokore.gst.payload.application.build.LayerOneCheck
import com.dynokore.gst.payload.application.build.NOT_WIRED
import com.dynokore.gst.payload.domain.SchematronCompiler
import com.dynokore.gst.payload.domain.SchematronValidator
import com.dynokore.gst.payload.domain.StagedPackSource
import com.dynokore.gst.payload.domain.ValidationOutcome
import com.dynokore.platform.integrationcanon.schematron.SchematronRunner
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.UUID

class LayerOneConfigurationTest {
    @Test
    fun `INV-AC-29337 the Schematron pack type of the build equals that of the layer-one adapter`() {
        BuildPayload.SCHEMATRON_PACK_TYPE shouldBe SchematronLayerOneCheck.SCHEMATRON
    }

    @Test
    fun `INV-AC-27232 the layer-one bean is the SchematronLayerOneCheck and not NOT_WIRED`() {
        ApplicationContextRunner()
            .withUserConfiguration(LayerOneConfiguration::class.java)
            .withBean(
                CompiledPackCache::class.java,
                {
                    CompiledPackCache(
                        SchematronRunner(),
                        object : StagedPackSource {
                            override fun fetch(packVersion: String) = null
                        },
                        SchematronCompiler { ByteArray(0) },
                    )
                },
            ).withBean(
                JooqRulePackReplica::class.java,
                { JooqRulePackReplica(DSL.using(SQLDialect.POSTGRES)) },
            ).run { ctx ->
                val bean = ctx.getBean(LayerOneCheck::class.java)
                bean.shouldBeInstanceOf<SchematronLayerOneCheck>()
                (bean === NOT_WIRED) shouldBe false
            }
    }

    @Test
    fun `INV-AC-30831 layer one asks the replica for exactly the two pack types the rule pack event handler stores`() {
        val asked = mutableListOf<String>()
        val rules =
            ActiveRulePacks { packType ->
                asked += packType
                if (packType ==
                    RulePackEventsHandler.SCHEMATRON_PACK_TYPE
                ) {
                    ReplicaPack("P-SCH", "1.0.0", "{}")
                } else {
                    null
                }
            }
        val validator =
            object : SchematronValidator {
                override fun validate(
                    packVersion: String,
                    document: ByteArray,
                ) = ValidationOutcome(emptyList())
            }

        SchematronLayerOneCheck(validator, rules).check(ByteArray(0), "1.0")

        asked.toSet() shouldBe
            setOf(RulePackEventsHandler.SCHEMATRON_PACK_TYPE, RulePackEventsHandler.SEVERITY_OVERRIDE_PACK_TYPE)
    }
}
