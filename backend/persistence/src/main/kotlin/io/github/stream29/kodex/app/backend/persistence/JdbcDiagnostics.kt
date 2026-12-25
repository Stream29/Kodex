package io.github.stream29.kodex.app.backend.persistence

import java.sql.SQLException

private val sqlDiagnostics = Regex("""(?im)\r?\n[ \t]*(?:Detail|Where|Statement|SQL):.*""")

public fun Throwable.jdbcDiagnosticMessage(): String? = when {
    // SQL detail/statement text can contain bound values. A wrapper's message can quote it too.
    this is SQLException && javaClass.name.startsWith("org.jetbrains.exposed.") ->
        "Database statement failed${sqlState?.let { " (SQLSTATE $it)" }.orEmpty()}"
    this is SQLException -> message?.substringBefore("SQL:")?.let { sqlDiagnostics.replace(it, "") }
    this is io.github.stream29.kodex.agentstorage.postgres.PostgresFailure ->
        message?.substringBefore("SQL:")?.let { sqlDiagnostics.replace(it, "") }
    else -> message
}
