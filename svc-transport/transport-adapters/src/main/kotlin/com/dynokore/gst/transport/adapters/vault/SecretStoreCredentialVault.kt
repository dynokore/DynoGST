package com.dynokore.gst.transport.adapters.vault

import com.dynokore.gst.transport.application.CredentialRef
import com.dynokore.gst.transport.application.CredentialVault
import com.dynokore.gst.transport.application.Secret
import com.dynokore.platform.serviceruntime.binding.SecretNotFound
import com.dynokore.platform.serviceruntime.binding.SecretRef
import com.dynokore.platform.serviceruntime.binding.SecretStore

/**
 * The [CredentialVault] over the platform `SecretStore` (STK-29: mounted files populated from the vault; no direct
 * vault SDK). Every call reads by reference at call time and keeps nothing: [holds] reads and drops the value and
 * answers a boolean, [read] hands the value to the caller in a redacting [Secret]. No value is stored, logged or put
 * in a message.
 * The credential reference is a name (INV-REQ-834 behaviour 4): the whole text matches [NAME], with no trimming and no
 * case change, and the secret is the file `ap/<name>` of the mount. Any other text (a path, a dot start, a trailing
 * space or line feed) is held by nothing and the store is not called (OWASP ASVS path handling; NIST SP 800-53 SI-10).
 * This is the only place that builds a `SecretRef` from an AP credential reference for reading.
 */
class SecretStoreCredentialVault(
    private val secrets: SecretStore,
) : CredentialVault {
    override fun holds(ref: CredentialRef): Boolean = lookup(ref) != null

    override fun read(ref: CredentialRef): Secret? = lookup(ref)?.let { Secret(it.reveal().toCharArray()) }

    private fun lookup(ref: CredentialRef) =
        if (!NAME.matches(ref.value)) {
            null
        } else {
            try {
                secrets.read(SecretRef("$DIRECTORY/${ref.value}"))
            } catch (_: SecretNotFound) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
}

private const val DIRECTORY = "ap"

// matches() needs the whole text, so a final line feed fails it
private val NAME = Regex("^[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}$")
