package com.dynokore.gst.gatewayauthz.token

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * The gateway's own workload tokens, one projected service-account token file per backend audience in [directory]
 * (NIST SP 800-207: every hop authenticated; RFC 8725 section 3.9: audience-bound tokens). [read] returns the token
 * for an audience, or null when the audience or the file is not valid (fail closed; the caller answers a route
 * configuration fault).
 *
 * The audience must match a DNS-1123 label (RFC 1123 section 2.1, at most 63 characters) as a whole string, and the
 * resolved file must stay inside the directory (exact-name allowlist, OWASP ASVS V12.3). The file is read fresh on
 * every call (the kubelet rotates the projection), stripped of one final line end only, and must be non-empty, at most
 * [maxTokenBytes] bytes, valid UTF-8 and free of whitespace and control characters.
 */
class WorkloadTokenFiles(
    private val directory: Path,
    private val maxTokenBytes: Int,
) {
    fun read(audience: String?): String? {
        if (audience == null || !AUDIENCE.matches(audience)) return null
        return try {
            val root = directory.toRealPath()
            val file = root.resolve(audience).toRealPath()
            if (!file.startsWith(root) || !Files.isRegularFile(file)) null else content(file)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun content(file: Path): String? {
        // The limit plus a two-byte line end plus one byte tells "too long" without reading the whole file.
        val bytes = Files.newInputStream(file).use { it.readNBytes(maxTokenBytes + LINE_END_ROOM + 1) }
        val trimmed =
            when {
                bytes.endsWith("\r\n") -> bytes.copyOf(bytes.size - 2)
                bytes.endsWith("\n") -> bytes.copyOf(bytes.size - 1)
                else -> bytes
            }
        val text = if (trimmed.isEmpty() || trimmed.size > maxTokenBytes) null else strictUtf8(trimmed)
        return text?.takeUnless {
            it.codePoints().anyMatch { c ->
                Character.isWhitespace(c) || Character.isSpaceChar(c) ||
                    Character.isISOControl(c)
            }
        }
    }

    private fun strictUtf8(bytes: ByteArray): String? =
        try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

    private fun ByteArray.endsWith(suffix: String): Boolean {
        val tail = suffix.toByteArray(StandardCharsets.US_ASCII)
        return size >= tail.size && copyOfRange(size - tail.size, size).contentEquals(tail)
    }

    companion object {
        /** RFC 1123 section 2.1 / Kubernetes DNS-1123 label, matched against the whole string. */
        val AUDIENCE = Regex("^[a-z][a-z0-9-]{0,62}$")
        const val DEFAULT_MAX_TOKEN_BYTES = 8192
        const val MIN_MAX_TOKEN_BYTES = 64
        private const val LINE_END_ROOM = 2
    }
}
