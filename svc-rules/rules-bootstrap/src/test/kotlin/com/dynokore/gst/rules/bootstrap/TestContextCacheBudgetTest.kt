package com.dynokore.gst.rules.bootstrap

import com.dynokore.platform.serviceruntime.pool.InstallationProfile
import com.dynokore.platform.serviceruntime.pool.LaneBudgets
import com.dynokore.platform.tenancyjooq.TenancyProbe
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

private const val CACHE_SIZE_PROPERTY = "spring.test.context.cache.maxSize"

/** True when [cacheSize] full pools of [poolMaximum] leave at least one ordinary connection slot of the server free. */
private fun poolsFit(
    cacheSize: Int,
    poolMaximum: Int,
    maxConnections: Int,
    reservedConnections: Int,
): Boolean = cacheSize * poolMaximum < maxConnections - reservedConnections

/**
 * INV-AC-29677: each cached Spring test context keeps its own application pool (INV-REQ-1230) on the one server of
 * [PostgresRules], so the context cache of the `test` task is bounded below the server's ordinary connection slots.
 */
class TestContextCacheBudgetTest {
    @Test
    fun `INV-AC-29677 the test task bounds the Spring test context cache to 8`() {
        System.getProperty(CACHE_SIZE_PROPERTY) shouldBe "8"
    }

    @Test
    fun `INV-AC-29677 the pools of the cached contexts cannot take every connection slot of the server`() {
        val cacheSize = checkNotNull(System.getProperty(CACHE_SIZE_PROPERTY)) { "$CACHE_SIZE_PROPERTY is not set" }
        val poolMaximum = LaneBudgets.defaults(InstallationProfile.MINIMAL, true).maximum
        val probe = TenancyProbe.connect(PostgresRules.pg.jdbcUrl, "rules_runtime", "rules_runtime_pw")
        val setting = { statement: String -> checkNotNull(probe.fetchValue(statement)).toString().toInt() }

        poolsFit(
            cacheSize.toInt(),
            poolMaximum,
            setting("show max_connections"),
            setting("show superuser_reserved_connections"),
        ) shouldBe true

        // the comparison itself: 14 pools of 7 are 98 connections, not less than 100 - 3
        poolsFit(14, 7, 100, 3) shouldBe false
        poolsFit(8, 7, 100, 3) shouldBe true
    }
}
