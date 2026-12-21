package io.github.stream29.kodex.utils.sqlite

import kotlinx.io.files.Path

internal actual fun normalizeSqlx4kPath(nativeFilePath: String): String =
    Path(nativeFilePath).toString()

internal actual fun formatSqlx4kFileUrl(normalizedFilePath: String): String {
    val isWindowsDrive = normalizedFilePath.length >= 2 &&
        normalizedFilePath[0].isLetter() &&
        normalizedFilePath[1] == ':'
    val pathForUrl = if (isWindowsDrive || normalizedFilePath.startsWith("\\\\")) {
        normalizedFilePath.replace('\\', '/')
    } else {
        normalizedFilePath
    }
    val encoded = buildString(pathForUrl.length) {
        for (ch in pathForUrl) {
            when (ch) {
                '%' -> append("%25")
                '?' -> append("%3F")
                '#' -> append("%23")
                else -> append(ch)
            }
        }
    }
    return if (encoded.startsWith("//")) {
        // Preserve UNC leading double-slash because sqlx strips a single "sqlite://" prefix.
        "sqlite://$encoded"
    } else {
        "sqlite:$encoded"
    }
}
