package com.dynokore.gst.transport.adapters.vault

import com.dynokore.gst.transport.application.AdapterCredentialState
import com.dynokore.gst.transport.application.AdapterCredentialStates
import com.dynokore.gst.transport.application.CredentialRef
import com.dynokore.gst.transport.application.CredentialRotationAudit
import com.dynokore.gst.transport.application.CredentialRotationLog
import com.dynokore.gst.transport.application.RotateCredential
import com.dynokore.gst.transport.application.RotateResult
import com.dynokore.gst.transport.application.RotationOutcome
import com.dynokore.gst.transport.application.RotationRefusal
import com.dynokore.gst.transport.domain.AdapterId
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import com.dynokore.platform.serviceruntime.binding.Secret
import com.dynokore.platform.serviceruntime.binding.SecretRef
import com.dynokore.platform.serviceruntime.binding.SecretStore
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * INV-AC-30481: an AP credential reference is a name read only inside the `ap` directory of the mount. The store is the
 * real `MountedFileSecretStore` over a mount that also holds other services' secrets, behind a recording wrapper.
 */
class ApCredentialNameTest {
    private val held = "held-credential"

    private class Recording(
        private val inner: SecretStore,
    ) : SecretStore {
        val reads = mutableListOf<String>()

        override fun read(ref: SecretRef): Secret {
            reads += ref.value
            return inner.read(ref)
        }
    }

    private fun mount(dir: Path) {
        mapOf(
            "ap/held-credential" to "ap-sentinel",
            "ap/ap-callback-primary" to "ap-second-sentinel",
            "db/transport_runtime" to "db-sentinel",
            "tenancy/binding-key-current" to "key-sentinel",
            "transport/ap-callback-primary" to "callback-sentinel",
        ).forEach { (ref, content) ->
            val file = dir.resolve(ref)
            Files.createDirectories(file.parent)
            Files.writeString(file, content)
        }
    }

    private val calls =
        listOf(
            held,
            "db/transport_runtime",
            "tenancy/binding-key-current",
            "transport/ap-callback-primary",
            "ap/held-credential",
            "../db/transport_runtime",
            ".hidden",
            "..",
            "held-credential ",
            "held-credential\n",
            "ap-callback-primary",
        )

    @Test
    fun `INV-AC-30481 reads only a name inside the ap directory`(
        @TempDir dir: Path,
    ) {
        mount(dir)
        val store = Recording(MountedFileSecretStore(dir))
        val vault = SecretStoreCredentialVault(store)
        for (text in calls) {
            val ref = CredentialRef(text)
            vault.holds(ref) shouldBe (text == held || text == "ap-callback-primary")
            val value = vault.read(ref)?.let { String(it.reveal()) }
            value shouldBe
                when (text) {
                    held -> "ap-sentinel"
                    "ap-callback-primary" -> "ap-second-sentinel"
                    else -> null
                }
        }
        // two calls per accepted name (holds, read); nothing else reached the store
        store.reads.toSet() shouldBe setOf("ap/held-credential", "ap/ap-callback-primary")
        store.reads.size shouldBe 4
    }

    private class States(
        var state: AdapterCredentialState,
    ) : AdapterCredentialStates {
        override fun load(adapter: AdapterId) = state

        override fun save(
            adapter: AdapterId,
            state: AdapterCredentialState,
        ) {
            this.state = state
        }
    }

    private class Log : CredentialRotationLog {
        val audits = mutableListOf<CredentialRotationAudit>()

        override fun find(
            adapter: AdapterId,
            credentialId: CredentialRef,
        ): RotationOutcome? = audits.map { it.outcome }.firstOrNull { it.credentialId == credentialId }

        override fun record(audit: CredentialRotationAudit) {
            audits += audit
        }
    }

    @Test
    fun `INV-AC-30481 refuses a rotation to a path reference and changes nothing`(
        @TempDir dir: Path,
    ) {
        mount(dir)
        val store = Recording(MountedFileSecretStore(dir))
        val initial = AdapterCredentialState(CredentialRef("adapter-1"))
        val states = States(initial)
        val log = Log()
        val rotate =
            RotateCredential(states, SecretStoreCredentialVault(store), log, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))
        val paths = calls.subList(1, calls.indexOf("../db/transport_runtime") + 1)
        paths.size shouldBe 5
        for (text in paths) {
            val result = rotate.rotate(AdapterId("adapter-1"), CredentialRef(text), Duration.ofHours(1), "user-1")
            (result as RotateResult.Refused).reason shouldBe RotationRefusal.UNKNOWN_REFERENCE
            states.state shouldBe initial
            log.audits.size shouldBe 0
        }
        store.reads.size shouldBe 0
    }
}
