package com.dynokore.platform.serviceruntime.identity

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads this pod's projected Kubernetes service-account token for the called service fresh on
 * every call (STK-26) — never cached, so the kubelet's own periodic rotation of
 * the projected file is visible on the very next call, with no restart, the
 * same discipline `MountedFileSecretStore` uses for STK-29.
 *
 * The file is chosen by the origin of the destination (scheme, host and port, RFC 6454), compared for equality with
 * the origins of the `calleeTokens` list (INV-AC-30019). Deny by default: a destination with no entry, or whose own
 * file is missing, unreadable or blank, throws [WorkloadTokenUnavailable]; the token of another entry is never used.
 * The list is the one [WorkloadIdentityProperties.afterPropertiesSet] accepts.
 */
class ProjectedServiceAccountTokenSource(
    calleeTokens: List<CalleeToken>,
) : WorkloadTokenSource {
    private val tokenPaths: Map<Origin, Path> =
        calleeTokens.associate {
            val origin = checkNotNull(Origin.ofBaseUrl(it.baseUrl)) { "a callee token entry has no valid base-url" }
            origin to Path.of(it.tokenPath)
        }

    override fun current(destination: URI): WorkloadToken {
        val origin =
            Origin.of(destination)
                ?: throw WorkloadTokenUnavailable("No workload token for a destination with no http or https origin")
        val path =
            tokenPaths[origin]
                ?: throw WorkloadTokenUnavailable("No workload token is configured for the origin $origin")
        return read(path)
    }

    private fun read(path: Path): WorkloadToken {
        val unavailable = "No projected service-account token at $path"
        if (!Files.isRegularFile(path)) throw WorkloadTokenUnavailable(unavailable)
        val content =
            try {
                Files.readString(path).trim()
            } catch (e: IOException) {
                throw WorkloadTokenUnavailable(unavailable, e)
            }
        if (content.isEmpty()) throw WorkloadTokenUnavailable(unavailable)
        return WorkloadToken(content)
    }
}

/**
 * There is no workload token to send: no entry is configured for the origin of the destination, or the projected token
 * file of that entry is not mounted, not yet written or not readable — an infrastructure or configuration failure,
 * not a refused call (CS-14). The request is not sent. The message holds no token and no path or query of the request.
 */
class WorkloadTokenUnavailable(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
