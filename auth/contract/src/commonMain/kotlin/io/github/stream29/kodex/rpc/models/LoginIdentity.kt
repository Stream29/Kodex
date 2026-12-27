package io.github.stream29.kodex.rpc.models

private val username = Regex("[a-z0-9][a-z0-9._-]{0,63}")
private val uuidShape = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val localPart = Regex("""[a-z0-9_+%-]+(\.[a-z0-9_+%-]+)*""")
private val domainLabel = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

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
