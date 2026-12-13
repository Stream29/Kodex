package io.github.stream29.kodex.mcp

import java.security.MessageDigest
import java.util.Base64

public actual fun pkceS256CodeChallenge(codeVerifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(codeVerifier.encodeToByteArray()))

internal fun sha256(input: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(input)
