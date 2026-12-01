package com.dynokore.gst.notification.adapters.delivery

import com.dynokore.gst.notification.application.delivery.PasscodeUnopenable
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** The delivery sealing key is read from a reference that one flat chart mount directory can hold. */
class PasscodeSecretReferenceFormTest {
    private val label = "a@x.test"
    private val passcode = "482913"
    private val newRef = "notification/message-delivery-sealing-private-key"
    private val oldRef = "message-delivery-sealing-private-key"
    private val pair: KeyPair = KeyPairGenerator.getInstance("RSA").also { it.initialize(3072) }.generateKeyPair()

    private fun pem(): String =
        "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----\n"

    private fun sealed(): String {
        val spec =
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified(label.toByteArray()))
        // nosemgrep: kotlin.lang.security.ecb-cipher.ecb-cipher
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
        cipher.init(Cipher.ENCRYPT_MODE, pair.public, spec)
        val ct = Base64.getUrlEncoder().withoutPadding().encodeToString(cipher.doFinal(passcode.toByteArray()))
        val keyId =
            MessageDigest
                .getInstance("SHA-256")
                .digest(pair.public.encoded)
                .take(8)
                .joinToString("") { String.format(Locale.ROOT, "%02x", it) }
        return "v1.$keyId.$ct"
    }

    private fun write(
        root: Path,
        relative: String,
    ) {
        val file = root.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, pem())
    }

    private fun opener(root: Path) = RsaOaepPasscodeOpener(MountedFileSecretStore(root))

    private fun assertFlat(root: Path) {
        Files.walk(root).use { paths ->
            paths.filter { it != root }.forEach {
                val depth = root.relativize(it).nameCount
                if (Files.isDirectory(it)) assertEquals(1, depth, "directory deeper than the mount: $it")
                if (Files.isRegularFile(it)) assertEquals(2, depth, "file not one directory below the root: $it")
            }
        }
    }

    @Test
    fun `INV-AC-30456 reads each secret from a flat mount directory`(
        @TempDir root: Path,
    ) {
        assertEquals("notification/message-delivery-sealing-private-key", RsaOaepPasscodeOpener.SECRET_REF)
        assertEquals(newRef, RsaOaepPasscodeOpener.SECRET_REF)
        write(root, newRef)
        assertFlat(root)
        assertTrue(Files.isRegularFile(root.resolve("notification/message-delivery-sealing-private-key")))
        assertEquals(passcode, opener(root).open(sealed(), label))
    }

    @Test
    fun `INV-AC-30456 does not read an old reference`(
        @TempDir root: Path,
    ) {
        assertEquals(newRef, RsaOaepPasscodeOpener.SECRET_REF)
        write(root, oldRef)
        assertThrows(PasscodeUnopenable::class.java) { opener(root).open(sealed(), label) }
    }

    @Test
    fun `INV-AC-30456 does not read the key under a look-alike file name`(
        @TempDir root: Path,
    ) {
        write(root, "$newRef-x")
        assertThrows(PasscodeUnopenable::class.java) { opener(root).open(sealed(), label) }
    }

    @Test
    fun `INV-AC-30456 does not read the key under a look-alike directory name`(
        @TempDir root: Path,
    ) {
        write(root, "notification-x/message-delivery-sealing-private-key")
        assertThrows(PasscodeUnopenable::class.java) { opener(root).open(sealed(), label) }
    }
}
