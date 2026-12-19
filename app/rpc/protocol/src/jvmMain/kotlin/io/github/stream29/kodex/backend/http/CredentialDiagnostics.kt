package io.github.stream29.kodex.backend.http

private val credentialValue = Regex(
    """(?im)(\b(?:proxy-authorization|authorization|set-cookie|cookie|kodex_session|x-api-key|api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|device[_-]?token|client[_-]?token|enrollment[_-]?token|token|client[_-]?secret|code[_-]?verifier|authorization[_-]?code|password)["']?\s*[:=][ \t]*)(?:"(?:\\.|[^"\\])*"?|'(?:\\.|[^'\\])*'?|[^\r\n<>,}&]+)""",
)
private val authScheme = Regex("""(?i)(\b(?:bearer|basic)[ \t]+)[^\s<>"',;\[\]]+""")
private val credentialToken = Regex("""\b(?:sk-(?:proj-)?[A-Za-z0-9_+/-]{16,}={0,2}|eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)""")
private val urlUserInfo = Regex("""(?i)([a-z][a-z0-9+.-]*://)[^\s/?#<>]+@""")
private val authUrlQuery = Regex("""(?i)([?&#](?:code|state|session_state|code_challenge|device_auth_id|user_code)=)[^\s&<>"']+""")

/** Secondary guard for diagnostic text; credential-bearing producers must not attach raw payloads. */
public fun String.protectDiagnosticCredentials(): String =
    credentialToken.replace(authScheme.replace(credentialValue.replace(
        authUrlQuery.replace(urlUserInfo.replace(this, "$1[redacted]@"), "$1[redacted]"),
    ) { "${it.groupValues[1]}[redacted]" }, "$1[redacted]"), "[redacted]")
