package io.github.stream29.kodex.mcp

public actual fun pkceS256CodeChallenge(codeVerifier: String): String =
    throw UnsupportedOperationException("PKCE OAuth is only supported on the JVM backend.")
