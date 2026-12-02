package com.dynokore.gst.payload.adapters

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.dynokore.gst.payload.adapters.preissuance.ConfigPreIssuanceModeSource
import com.dynokore.gst.payload.application.preissuance.PreIssuanceModeUnavailable
import com.dynokore.gst.payload.domain.PreIssuanceMode
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.configresolver.PolicyScope
import com.dynokore.platform.configresolver.PolicySource
import com.dynokore.platform.configresolver.ResolvedSetting
import com.dynokore.platform.configresolver.ScopeLevel
import com.dynokore.platform.configresolver.SelectedOption
import com.dynokore.platform.configresolver.VariationPointKey
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.util.UUID

/** INV-AC-31540: the VP-26 mode of the entity on the invoice date; anything but one known option fails closed. */
class ConfigPreIssuanceModeSourceTest {
    private val tenant = TenantId(UUID.randomUUID())
    private val date = LocalDate.of(2026, 3, 20)

    private class Reader(
        private val answer: (LocalDate) -> ResolvedSetting,
    ) : PolicyReader {
        val calls = mutableListOf<Triple<VariationPointKey, PolicyScope, LocalDate>>()

        override fun resolve(
            key: VariationPointKey,
            scope: PolicyScope,
            at: LocalDate,
        ): ResolvedSetting {
            calls.add(Triple(key, scope, at))
            return answer(at)
        }
    }

    private fun setting(
        at: LocalDate,
        vararg keys: String,
        source: PolicySource = PolicySource.CatalogueDefault,
    ) = ResolvedSetting(VariationPointKey("VP-26"), at, keys.map { SelectedOption(it) }, source)

    private fun source(reader: PolicyReader) = ConfigPreIssuanceModeSource(reader) { tenant }

    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(ConfigPreIssuanceModeSource::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list
    }

    private fun failsWith(
        reader: Reader,
        reason: String,
    ) {
        val events =
            logged {
                val failure = shouldThrow<PreIssuanceModeUnavailable> { source(reader).modeOf("E-1", date) }
                failure.entityRef shouldBe "E-1"
                failure.message shouldContain "E-1"
            }
        events shouldHaveSize 1
        events.single().formattedMessage shouldContain "E-1"
        events.single().formattedMessage shouldContain reason
    }

    @Test
    fun `INV-AC-31540 the reader is asked for VP-26 at the entity scope on the invoice date`() {
        val reader = Reader { setting(it, "OFF") }
        source(reader).modeOf("E-1", date) shouldBe PreIssuanceMode.OFF
        val (key, scope, at) = reader.calls.single()
        key shouldBe VariationPointKey("VP-26")
        at shouldBe date
        scope.tenant shouldBe tenant
        scope.entity shouldBe "E-1"
        scope.ref(ScopeLevel.ENTITY)?.id shouldBe "E-1"
    }

    @Test
    fun `INV-AC-31540 the catalogue default advisory gives ADVISORY`() {
        source(Reader { setting(it, "ADVISORY") }).modeOf("E-1", date) shouldBe PreIssuanceMode.ADVISORY
    }

    @Test
    fun `INV-AC-31540 exactly one known key gives that mode`() {
        PreIssuanceMode.entries.forEach { mode ->
            source(Reader { setting(it, mode.name, source = overrideSource()) }).modeOf("E-1", date) shouldBe mode
        }
    }

    @Test
    fun `INV-AC-31540 two different selections fail closed and log entity and reason`() {
        failsWith(Reader { setting(it, "ADVISORY", "OFF") }, "2 options")
    }

    @Test
    fun `INV-AC-31540 two equal selections fail closed`() {
        failsWith(Reader { setting(it, "OFF", "OFF") }, "2 options")
    }

    @Test
    fun `INV-AC-31540 an unknown key fails closed`() {
        failsWith(Reader { setting(it, "STRICT") }, "unknown option key 'STRICT'")
    }

    @Test
    fun `INV-AC-31540 a differently cased key fails closed`() {
        failsWith(Reader { setting(it, "off") }, "unknown option key 'off'")
        failsWith(Reader { setting(it, "Blocking_In_Erp") }, "unknown option key")
    }

    @Test
    fun `INV-AC-31540 a failed read fails closed with the cause and is not answered ADVISORY`() {
        val reader = Reader { error("store down") }
        val events =
            logged {
                val failure = shouldThrow<PreIssuanceModeUnavailable> { source(reader).modeOf("E-1", date) }
                (failure.cause as IllegalStateException).message shouldBe "store down"
            }
        events.single().formattedMessage shouldContain "E-1"
        events.single().formattedMessage shouldContain "failed"
    }

    @Test
    fun `INV-AC-31540 the date asked is the invoice date, not today`() {
        val old = LocalDate.of(2001, 1, 2)
        val reader = Reader { setting(it, if (it == old) "BLOCKING_IN_ERP" else "OFF") }
        source(reader).modeOf("E-1", old) shouldBe PreIssuanceMode.BLOCKING_IN_ERP
        reader.calls.single().third shouldBe old
    }

    private fun overrideSource() = PolicySource.Override(ScopeLevel.ENTITY, "E-1", UUID.randomUUID())
}
