package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl
import io.ktor.http.encodeURLPath
import kotlinx.io.files.Path

internal actual suspend fun launchWorkspaceFile(path: Path): LocalFileOpened {
    val argument = if (currentOsPlatform() == OsPlatform.Windows) {
        val slashPath = path.toString().replace('\\', '/')
        val prefix = if (slashPath.startsWith("//")) "file:" else "file:///"
        prefix + slashPath.encodeURLPath(encodeSlash = false)
    } else {
        path.toString()
    }
    return when (val result = openExternalUrl(argument)) {
        OpenExternalUrlResult.Started -> LocalFileOpened(true)
        is OpenExternalUrlResult.Failed -> LocalFileOpened(false, result.message)
    }
}
