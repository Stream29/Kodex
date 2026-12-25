package io.github.stream29.kodex.backend.http

import io.ktor.http.HttpStatusCode
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap

public actual fun credentialFailure(operation: String, failure: Throwable): CredentialDiagnostic {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val text = buildString {
        append(operation)
        fun visit(error: Throwable, relation: String, depth: Int) {
            if (!seen.add(error)) return
            append(relation)
            if (depth >= 12 || seen.size >= 32) {
                append("[exception chain truncated]")
                return
            }
            when (error) {
                is CredentialDiagnostic -> append(error.message)
                else -> {
                    append(error.javaClass.simpleName.ifEmpty { error.javaClass.name })
                    if (error is SQLException) {
                        error.sqlState?.takeIf { it.matches(Regex("[A-Z0-9]{5}")) }?.let { append(" SQLSTATE ").append(it) }
                    }
                    if (error is java.net.URISyntaxException && error.index >= 0) append(" at index ").append(error.index)
                    val message = error.message.orEmpty()
                    if (error is java.net.SocketException) {
                        // OS messages may end with an address; retain the known failure, not its payload.
                        socketReasons.firstOrNull { message.contains(it, ignoreCase = true) }?.let { append(": ").append(it) }
                    }
                    if (message.startsWith("MCP OAuth ")) {
                        // MCP's public exception carries the local phase and HTTP status in text,
                        // but may also quote the endpoint, raw descriptions, or unknown credentials.
                        val status = mcpStatus.find(message.take(DiagnosticLimit))?.groupValues?.get(1)?.toIntOrNull()
                        append("; ").append(providerDenial("MCP OAuth", status, message).message)
                    }
                }
            }
            error.cause?.let { visit(it, "; caused by ", depth + 1) }
            if (error is SQLException) error.nextException?.let { visit(it, "; next SQL exception ", depth + 1) }
            for (suppressed in error.suppressed) {
                if (seen.size >= 32) { append("; [suppressed exceptions truncated]"); break }
                visit(suppressed, "; suppressed ", depth + 1)
            }
        }
        visit(failure, ": ", 0)
    }
    return CredentialDiagnostic(text.boundCredentialDiagnostic()).also { it.stackTrace = failure.stackTrace }
}

private val socketReasons = listOf("Address already in use", "Connection refused", "Connection reset", "Network is unreachable", "Permission denied", "Broken pipe")
private val mcpStatus = Regex("""\(HTTP ([1-5][0-9]{2})\)""")

public actual fun providerDenial(operation: String, status: Int?, vararg descriptions: String?): CredentialDiagnostic =
    buildProviderDenial(
        operation = operation,
        statusLabel = status?.let { "HTTP $it ${HttpStatusCode.fromValue(it).description}" },
        descriptions = descriptions,
    )
