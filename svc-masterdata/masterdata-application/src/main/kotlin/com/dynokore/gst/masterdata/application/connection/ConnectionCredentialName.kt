package com.dynokore.gst.masterdata.application.connection

/**
 * INV-REQ-834 behavior 4: the credential reference of a connection is a name, never a path. An allow rule, so it fails
 * closed (OWASP ASVS file path handling: input is used only as a validated name inside a fixed directory; NIST SP
 * 800-53 SI-10 and AC-6).
 */
private val CONNECTION_SECRET_NAME = Regex("^[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}$")

/** Holds when the whole [text], exactly as given (no trimming, no case change), is a connection secret name. */
fun isConnectionSecretName(text: String): Boolean = CONNECTION_SECRET_NAME.matches(text)
