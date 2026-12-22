package io.github.stream29.kodex.utils.externalurl

import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.runHandoffLauncher
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val InvalidCommandMessage =
    "The URL could not be prepared for the system URL opener."
private const val UnknownAcceptanceMessage =
    "Could not confirm whether the system URL opener accepted the request; check the target before retrying."

@OptIn(ExperimentalNativeApi::class)
public actual suspend fun openExternalUrl(url: String): OpenExternalUrlResult {
    if (url.isBlank()) return OpenExternalUrlResult.Failed("The URL must not be blank.")
    if ('\u0000' in url) {
        currentCoroutineContext().ensureActive()
        return OpenExternalUrlResult.Failed("The URL must not contain NUL.")
    }
    val command = try {
        when (Platform.osFamily) {
            OsFamily.MACOSX -> ProcessCommand(
                executable = "open",
                arguments = listOf(url),
            )

            OsFamily.LINUX -> ProcessCommand(
                executable = "xdg-open",
                arguments = listOf(url),
            )

            OsFamily.WINDOWS -> ProcessCommand(
                executable = "rundll32.exe",
                arguments = listOf("url.dll,FileProtocolHandler", url),
            )

            else -> return OpenExternalUrlResult.Failed(
                "Opening external URLs is unsupported on this host.",
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalArgumentException) {
        return OpenExternalUrlResult.Failed(InvalidCommandMessage)
    }

    return try {
        val exitCode = runHandoffLauncher(command)
        if (exitCode == 0) {
            OpenExternalUrlResult.Started
        } else {
            OpenExternalUrlResult.Failed(
                "The system URL opener exited with status $exitCode.",
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Error) {
        throw error
    } catch (_: Exception) {
        OpenExternalUrlResult.Failed(UnknownAcceptanceMessage)
    }
}
