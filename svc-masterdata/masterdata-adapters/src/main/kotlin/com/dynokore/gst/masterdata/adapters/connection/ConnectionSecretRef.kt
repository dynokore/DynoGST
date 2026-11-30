package com.dynokore.gst.masterdata.adapters.connection

import com.dynokore.platform.serviceruntime.binding.SecretRef

/**
 * INV-REQ-834 behavior 4: the credential reference of a connection is a name, never a path, and is read only inside the
 * connection secret directory of this service. This file is the only place that builds a [SecretRef] from the
 * credential reference of a connection record or of a request. An allow rule, so it fails closed (OWASP ASVS file path
 * handling: input is used only as a validated name inside a fixed directory; NIST SP 800-53 SI-10 and AC-6).
 */
private const val CONNECTION_SECRET_DIRECTORY = "masterdata-connection/"

private val CONNECTION_SECRET_NAME = Regex("^[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}$")

/** Holds when the whole [text], exactly as given (no trimming, no case change), is a connection secret name. */
fun isConnectionSecretName(text: String): Boolean = CONNECTION_SECRET_NAME.matches(text)

/** The reference of the connection secret named [text]; null, which callers treat as an absent secret, otherwise. */
fun connectionSecretRef(text: String): SecretRef? =
    if (isConnectionSecretName(text)) SecretRef(CONNECTION_SECRET_DIRECTORY + text) else null
