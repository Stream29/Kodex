package io.github.stream29.kodex.rpc.models

/** A canonical lookup key, not an internal user ID or proof of mailbox ownership. */
public sealed interface LoginIdentity {
    /** Lowercase ASCII, with no surrounding spaces. */
    public val value: String

    /** A 1–64 character username, excluding UUID-shaped strings. */
    public class Username internal constructor(override val value: String) : LoginIdentity

    /** An address of at most 254 characters. Dots and plus tags are significant. */
    public class Email internal constructor(override val value: String) : LoginIdentity
}

/**
 * Strips only outer ASCII spaces and rejects other whitespace, controls and non-ASCII input.
 * An `@` selects email syntax exclusively. Returns null for any invalid or empty login.
 */
public expect fun parseLoginIdentity(input: String): LoginIdentity?

/**
 * Returns null only for absent, empty or ASCII-space-only input.
 * @throws IllegalArgumentException if a supplied value is not an email address.
 */
public expect fun parseOptionalEmail(input: String?): LoginIdentity.Email?

/**
 * Trims outer characters from the locale-independent whitespace table in
 * `scripts/maintenance/v21-to-v22.sql:77-78`, then rejects empty output, NUL (`\u0000`),
 * and remaining C0 (`\u0001`–`\u001F`), DEL (`\u007F`), or C1 (`\u0080`–`\u009F`) controls.
 * Returns null for any invalid display name.
 */
public expect fun normalizeDisplayName(raw: String): String?
