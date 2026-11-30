package com.dynokore.gst.access.bootstrap

import com.dynokore.gst.access.adapters.invitation.HmacInvitationCodes
import com.dynokore.gst.access.adapters.link.PemSealingKeys
import com.dynokore.gst.access.application.invitation.InvitationKeyUnavailable
import com.dynokore.gst.access.domain.grant.TenantRef
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * INV-AC-30454 (INV-REQ-1231 behaviour 5): the secret references of svc-access are `<directory>/<file>`, so one flat
 * mount directory per mounted object can hold them. The real MountedFileSecretStore reads the regular file at the mount
 * root plus the reference.
 */
class SecretReferenceFormTest {
    private val tenant = TenantRef("tenant-30454")
    private val version = TestSecrets.INVITATION_KEY_VERSION
    private val pem = TestSecrets.pem(TestSecrets.deliveryKeyPair.public)

    private val newDeliveryRef = "access/message-delivery-sealing-public-key"
    private val newInvitationRef = "access/invitation-code-key-$version"
    private val oldDeliveryRef = "message-delivery-sealing-public-key"
    private val oldInvitationRef = "access/invitation-code-key/$version"

    private fun mountWith(
        deliveryRef: String,
        invitationRef: String,
    ): Path {
        val root = Files.createTempDirectory("access-reference-form")
        root.toFile().deleteOnExit()
        write(root, deliveryRef, pem)
        write(root, invitationRef, TestSecrets.INVITATION_KEY)
        return root
    }

    private fun write(
        root: Path,
        ref: String,
        text: String,
    ) {
        val file = root.resolve(ref)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun expectedCode(invitationRef: String): String {
        val key = SecretKeySpec(TestSecrets.INVITATION_KEY.toByteArray(), "HmacSHA256")
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        val bytes = mac.doFinal("access-invitation-code:v1:${tenant.value}:$invitationRef".toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** The mount as the chart lays it out: directories of plain files, none deeper than one directory. */
    private fun assertFlat(root: Path) {
        Files.walk(root).use { paths ->
            paths.filter { it != root }.forEach { p ->
                val depth = root.relativize(p).nameCount
                if (Files.isDirectory(p)) {
                    assertEquals(1, depth, "directory $p is deeper than one level")
                } else {
                    assertTrue(Files.isRegularFile(p), "$p is not a plain file")
                    assertTrue(depth <= 2, "file $p lies deeper than one directory")
                }
            }
        }
    }

    @Test
    fun `INV-AC-30454 reads each secret from a flat mount directory`() {
        assertEquals("access/message-delivery-sealing-public-key", PemSealingKeys.SECRET_REF)
        assertEquals("access/invitation-code-key-", HmacInvitationCodes.KEY_PATH_PREFIX)
        val root = mountWith(newDeliveryRef, newInvitationRef)
        assertFlat(root)
        val store = MountedFileSecretStore(root)

        val keys = SignedLinkIssueUseCases().sealingKeys(store)
        assertEquals(TestSecrets.deliveryKeyPair.public, keys.current().key)

        val code = HmacInvitationCodes(store).codeOf(tenant, "INVN-1", version)
        assertEquals(expectedCode("INVN-1"), code)
    }

    @Test
    fun `INV-AC-30454 does not read an old reference`() {
        val root = mountWith(oldDeliveryRef, oldInvitationRef)
        val store = MountedFileSecretStore(root)

        assertNotEquals(oldDeliveryRef, PemSealingKeys.SECRET_REF)
        assertNotEquals(oldInvitationRef, HmacInvitationCodes.KEY_PATH_PREFIX + version)
        assertThrows<Exception> { SignedLinkIssueUseCases().sealingKeys(store) }
        assertThrows<InvitationKeyUnavailable> { HmacInvitationCodes(store).codeOf(tenant, "INVN-1", version) }
    }
}
