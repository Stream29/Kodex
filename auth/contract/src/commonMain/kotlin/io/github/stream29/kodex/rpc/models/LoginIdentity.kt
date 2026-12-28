package io.github.stream29.kodex.rpc.models

private val username = Regex("[a-z0-9][a-z0-9._-]{0,63}")
private val uuidShape = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val localPart = Regex("""[a-z0-9_+%-]+(\.[a-z0-9_+%-]+)*""")
private val domainLabel = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
// Exact character table from scripts/maintenance/v21-to-v22.sql:77-78 (locale-independent).
private const val displayNameWhitespace =
    "\u0009\u000A\u000B\u000C\u000D\u001C\u001D\u001E\u001F\u0020\u00A0\u1680" +
        "\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000"

public actual fun parseLoginIdentity(input: String): LoginIdentity? {
    val trimmed = input.trim(' ')
    if (trimmed.length !in 1..254 || trimmed.any { it !in '!'..'~' }) return null
    val value = trimmed.lowercase()
    val at = value.indexOf('@')
    if (at < 0) {
        if (!username.matches(value) || uuidShape.matches(value)) return null
        return LoginIdentity.Username(value)
    }
    if (at !in 1..64 || at != value.lastIndexOf('@') || !localPart.matches(value.substring(0, at))) return null
    val labels = value.substring(at + 1).split('.')
    if (labels.size < 2 || !labels.all(domainLabel::matches)) return null
    return LoginIdentity.Email(value)
}

public actual fun parseOptionalEmail(input: String?): LoginIdentity.Email? {
    if (input == null || input.all { it == ' ' }) return null
    return requireNotNull(parseLoginIdentity(input) as? LoginIdentity.Email) { "Invalid email address" }
}

public actual fun normalizeDisplayName(raw: String): String? {
    val trimmed = raw.trim { it in displayNameWhitespace }
    if (trimmed.isEmpty() || trimmed.any { it in '\u0000'..'\u001F' || it in '\u007F'..'\u009F' }) return null
    return trimmed
}
