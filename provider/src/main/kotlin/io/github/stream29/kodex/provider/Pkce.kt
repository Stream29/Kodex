package io.github.stream29.kodex.provider

import java.security.MessageDigest
import java.util.Base64

internal fun pkceCodeChallenge(codeVerifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(codeVerifier.encodeToByteArray()),
    )
