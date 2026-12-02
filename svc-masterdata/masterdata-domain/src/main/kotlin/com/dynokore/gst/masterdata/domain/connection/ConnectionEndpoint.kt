package com.dynokore.gst.masterdata.domain.connection

import java.net.URI
import java.net.URISyntaxException

/**
 * INV-REQ-834 behavior 5: whether a credential may be sent to an endpoint text. An allow rule, so it fails closed
 * (RFC 6750 section 5.3, NIST SP 800-53 SC-8, OWASP SSRF Prevention Cheat Sheet). The whole text must parse as a URI
 * that is absolute and not opaque, its scheme must equal https without regard to case, its host must be present and
 * not empty, and it must carry no user information. A text that does not parse is refused, never thrown. The record
 * itself is not checked, so a stored record of a refused form can still be read.
 */
object ConnectionEndpoint {
    private const val HTTPS = "https"

    fun allowsCredential(text: String): Boolean {
        val uri =
            try {
                URI(text)
            } catch (_: URISyntaxException) {
                return false
            }
        return uri.isAbsolute &&
            !uri.isOpaque &&
            uri.scheme.equals(HTTPS, ignoreCase = true) &&
            !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null
    }
}
