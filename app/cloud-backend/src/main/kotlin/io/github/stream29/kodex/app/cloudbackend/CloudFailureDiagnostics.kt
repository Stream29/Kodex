package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.serializationDiagnostic
import io.github.stream29.kodex.backend.http.BusinessWireException
import kotlinx.serialization.SerializationException
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap

private val sqlDiagnostics = Regex("""(?im)\r?\n[ \t]*(?:Detail|Where|Statement|SQL):.*""")
private fun Throwable.diagnosticMessage(): String? = when {
    this is BusinessWireException -> message
    this is SerializationException -> serializationDiagnostic()
    // SQL detail/statement text can contain bound values. A wrapper's message can quote it too.
    this is SQLException && javaClass.name.startsWith("org.jetbrains.exposed.") ->
        "Database statement failed${sqlState?.let { " (SQLSTATE $it)" }.orEmpty()}"
    this is SQLException -> message?.substringBefore("SQL:")?.let { sqlDiagnostics.replace(it, "") }
    this is io.github.stream29.kodex.agentstorage.postgres.PostgresFailure ->
        message?.substringBefore("SQL:")?.let { sqlDiagnostics.replace(it, "") }
    this is io.ktor.client.plugins.ResponseException ->
        "Upstream HTTP ${response.status.value} ${response.status.description}"
    else -> message
}?.protectDiagnosticCredentials()

private fun Throwable.diagnosticType(): String =
    (this as? DiagnosticThrowable)?.originalType ?: javaClass.simpleName.ifEmpty { javaClass.name }

internal fun Throwable.businessDiagnostic(): String {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return buildString {
        fun add(failure: Throwable, relation: String, depth: Int) {
            if (depth == 12 || seen.size == 24) {
                append("; [additional causes omitted]")
                return
            }
            if (!seen.add(failure)) return
            append(relation).append(failure.diagnosticType())
            failure.diagnosticMessage()?.takeIf(String::isNotBlank)?.let { append(": ").append(it) }
            failure.cause?.let { add(it, "; caused by ", depth + 1) }
            failure.suppressed.take(4).forEach { add(it, "; suppressed ", depth + 1) }
        }
        add(this@businessDiagnostic, "", 0)
    }.boundDiagnostic()
}

/** Give the logger the original Throwable unless its messages need a credential-safe projection. */
internal fun Throwable.forDiagnosticLog(): Throwable {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    fun project(failure: Throwable, depth: Int): Throwable {
        if (depth == 32 || !seen.add(failure)) return IllegalStateException("Additional or repeated diagnostic cause")
        val nested = failure.cause?.let { project(it, depth + 1) }
        val suppressed = failure.suppressed.map { project(it, depth + 1) }
        val safe = failure.diagnosticMessage()?.singleLineDiagnostic()
        if (safe == failure.message && nested === failure.cause &&
            suppressed.zip(failure.suppressed).all { (a, b) -> a === b }
        ) return failure
        return DiagnosticThrowable(failure.diagnosticType(), safe, nested).apply {
            stackTrace = failure.stackTrace
            suppressed.forEach(::addSuppressed)
        }
    }
    return project(this, 0)
}

private class DiagnosticThrowable(val originalType: String, message: String?, cause: Throwable?) :
    RuntimeException(message, cause) {
    override fun toString(): String = message?.let { "$originalType: $it" } ?: originalType
}
