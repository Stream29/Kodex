package io.github.stream29.kodex.utils.shellclient

import kotlinx.io.files.Path
import java.nio.file.Files
import java.nio.file.Paths

internal actual fun Path.isRegularFileForShellResolution(): Boolean =
    runCatching { Files.isRegularFile(Paths.get(toString())) }
        .getOrDefault(false)
