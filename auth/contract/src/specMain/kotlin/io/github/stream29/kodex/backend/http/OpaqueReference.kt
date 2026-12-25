package io.github.stream29.kodex.backend.http

/** Exactly 128 bits encoded using unpadded, canonical base64url. */
public expect fun isBusinessOpaqueReference(text: String): Boolean
