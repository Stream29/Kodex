package io.github.stream29.kodex.utils.sqlite

import java.io.File

internal actual fun normalizeSqlx4kPath(nativeFilePath: String): String {
    val normalized = File(nativeFilePath).absoluteFile.normalize().path
    require('?' !in normalized) {
        "JVM SQLite file path must not contain '?': '$normalized'."
    }
    return normalized
}

internal actual fun formatSqlx4kFileUrl(normalizedFilePath: String): String =
    "sqlite:$normalizedFilePath"
