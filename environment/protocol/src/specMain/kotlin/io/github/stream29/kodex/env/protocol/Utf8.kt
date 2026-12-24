package io.github.stream29.kodex.env.protocol

/**
 * Returns true iff all of [bytes] form a well-formed UTF-8 sequence (RFC 3629).
 * Accepts empty input, NUL, BOM, U+FFFD, noncharacters and U+10FFFF.
 * Invalid bytes, incomplete or overlong sequences, surrogate encodings and values
 * above U+10FFFF return false. Does not modify or retain [bytes].
 */
public expect fun isStrictUtf8(bytes: ByteArray): Boolean
