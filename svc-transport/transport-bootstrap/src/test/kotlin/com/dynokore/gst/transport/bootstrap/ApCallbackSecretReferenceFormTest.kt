package com.dynokore.gst.transport.bootstrap

import com.dynokore.gst.transport.adapters.http.ApCallbackSignatureFilter
import com.dynokore.gst.transport.application.AccessPointAdapters
import com.dynokore.gst.transport.application.AccessPointPort
import com.dynokore.gst.transport.domain.AdapterId
import com.dynokore.gst.transport.domain.SenderVerifier
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * INV-AC-30462: the callback secret of an adapter is a plain file in the one directory `transport`, the form the chart
 * mounts (one directory per mounted object, only plain files). The real [MountedFileSecretStore] reads it; the old
 * two-directory reference is not read.
 */
class ApCallbackSecretReferenceFormTest {
    private val adapter = "ap-one"

    private val adapters =
        object : AccessPointAdapters {
            override fun find(id: AdapterId): AccessPointPort? = null

            override fun ids(): Set<AdapterId> = setOf(AdapterId(adapter))
        }

    private fun filterOver(mount: Path) =
        ApCallbackSignatureFilter(adapters, MountedFileSecretStore(mount), SenderVerifier(Clock.systemUTC()))

    private fun call(
        mount: Path,
        key: String,
    ): Triple<Int, Boolean, String> {
        val body = """{"x":1}"""
        val timestamp = (System.currentTimeMillis() / MILLIS).toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        val signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal("$timestamp.$body".toByteArray()))
        val request = MockHttpServletRequest("POST", "/v1/ap/$adapter/notifications")
        request.requestURI = "/v1/ap/$adapter/notifications"
        request.setContent(body.toByteArray())
        request.addHeader(ApCallbackSignatureFilter.TIMESTAMP_HEADER, timestamp)
        request.addHeader(ApCallbackSignatureFilter.SIGNATURE_HEADER, signature)
        val response = MockHttpServletResponse()
        var reached = false
        filterOver(mount).doFilter(request, response, FilterChain { _, _ -> reached = true })
        return Triple(response.status, reached, response.contentAsString)
    }

    private fun write(
        mount: Path,
        reference: String,
        value: String,
    ) {
        val file = mount.resolve(reference)
        Files.createDirectories(file.parent)
        Files.writeString(file, value)
    }

    @Test
    fun `INV-AC-30462 reads each secret from a flat mount directory`(
        @TempDir mount: Path,
    ) {
        ApCallbackSignatureFilter.SECRET_PREFIX shouldBe "transport/ap-callback-"
        write(mount, "transport/ap-callback-$adapter", KEY)
        // the mount is laid out as the chart mounts it: directories of plain files, none deeper than one level
        Files.walk(mount).use { paths ->
            paths.filter { it != mount }.forEach { path ->
                val depth = mount.relativize(path).nameCount
                if (Files.isRegularFile(path)) depth shouldBe 2 else depth shouldBe 1
            }
        }
        call(mount, KEY).let { it.first to it.second } shouldBe (200 to true)
    }

    @Test
    fun `INV-AC-30462 does not read an old reference`(
        @TempDir mount: Path,
    ) {
        write(mount, "transport/ap-callback/$adapter", KEY)
        val (status, reached, body) = call(mount, KEY)
        status shouldBe 401
        body shouldContain "SRT-003"
        reached shouldBe false
    }

    private companion object {
        const val KEY = "callback-secret-0123456789"
        const val MILLIS = 1000L
    }
}
