package io.github.stream29.kodex.utils.osenvironment

import kotlinx.io.files.Path

public actual fun environmentVariable(name: String): String? =
    System.getenv(name)

public actual fun userHomeDirectory(): Path? =
    userHomeDirectoryFromEnvironment()
        ?: System.getProperty("user.home")?.takeIf(String::isNotBlank)?.let(::Path)

public actual fun processId(): Long =
    ProcessHandle.current().pid()
