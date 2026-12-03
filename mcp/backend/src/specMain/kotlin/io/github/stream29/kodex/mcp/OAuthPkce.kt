package io.github.stream29.kodex.mcp

/**
 * Computes the RFC 7636 `S256` PKCE code challenge (`BASE64URL-ENCODE(SHA256(ASCII(codeVerifier)))`)
 * without trailing `=` padding.
 */
public expect fun pkceS256CodeChallenge(codeVerifier: String): String
