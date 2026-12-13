@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.utils.kotlinxiocoroutines.readBytes
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlinx.cinterop.convert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.posix.chmod
import platform.posix.mkdir

internal actual val defaultLocalAppEngine: LocalAppEngine = LocalAppEngine.Chrome
internal actual val chromeAppSupported: Boolean = true

internal actual suspend fun withChromeApp(
    stopRequested: () -> Boolean, block: suspend (suspend (String) -> Int) -> Int,
): Int = withLinuxChromeApp(stopRequested, block = block)

private fun defaultChromeProfile(): Path = Path(requireUserHomeDirectory(), ".kodex", "app", "chrome-profile")

internal suspend fun runLinuxChromeApp(url: String, stopRequested: () -> Boolean, executable: String, profile: Path): Int =
    withLinuxChromeApp(stopRequested, executable, profile) { open -> open(url) }

internal suspend fun withLinuxChromeApp(
    stopRequested: () -> Boolean,
    executable: String = "google-chrome",
    profile: Path = defaultChromeProfile(),
    block: suspend (open: suspend (String) -> Int) -> Int,
): Int {
    if (stopRequested()) return 130
    val appDirectory = checkNotNull(profile.parent)
    SystemFileSystem.createDirectories(appDirectory)
    val lock = DesktopFileLease.tryAcquire(Path(appDirectory, ".chrome-profile.lock"))
    if (lock == null) {
        println("Kodex app is already running.")
        return 0
    }
    return lock.use {
        block { url ->
            if (stopRequested()) {
                130
            } else {
                val path = profile.toString()
                if (!SystemFileSystem.exists(profile)) {
                    check(mkdir(path, 0x1c0.convert()) == 0) { "Cannot create the Chrome profile." }
                }
                check(SystemFileSystem.metadataOrNull(profile)?.isDirectory == true &&
                    chmod(path, 0x1c0.convert()) == 0
                ) { "Cannot secure the Chrome profile." }
                repairLinuxChromeWindowPlacement(profile)
                launchLinuxChromeApp(url, stopRequested, executable, path)
            }
        }
    }
}

private val desktopLaunchUrlPattern = Regex(
    """http://127\.0\.0\.1:[0-9]+($DesktopRelayLaunchRoute|$DesktopConnectLaunchRoute)\?ticket=${SecretHexPattern.pattern}""",
)

// Chrome derives its Wayland app ID from the initial URL's host and path (not port or query).
// Change only the initial paths emitted by our loopback host, preserving the ticket verbatim.
private fun chromeAppUrl(url: String): String =
    desktopLaunchUrlPattern.matchEntire(url)?.groups?.get(1)?.let { url.replaceRange(it.range, LinuxChromeLaunchRoute) }
        ?: url

/**
 * The POSIX process client requires setpgid before exec, so the fixed guard owns its group.
 * It stays alive until Chrome exits,
 * reports only Chrome's numeric status, then terminates that same group before it can be reused.
 * The URL is passed as an argument, never interpolated into shell code or written to diagnostics.
 */
private suspend fun launchLinuxChromeApp(
    url: String,
    stopRequested: () -> Boolean,
    executable: String,
    profile: String,
): Int {
    if (stopRequested()) return 130
    val owner = CoroutineScope(SupervisorJob(currentCoroutineContext()[Job]) + Dispatchers.Default)
    var client: ProcessClient? = null
    var process: ProcessSession? = null
    var failure: Throwable? = null
    try {
        val ownedClient = owner.ProcessClient()
        client = ownedClient
        val started = ownedClient.start(ProcessCommand(
            executable = "/bin/sh",
            arguments = listOf(
                "-c", chromeGuard, "kodex-chrome-guard", executable,
                "--user-data-dir=$profile", "--no-first-run", "--no-default-browser-check",
                "--disable-background-mode", "--ozone-platform-hint=auto", "--app=${chromeAppUrl(url)}",
            ),
            environment = chromeSessionEnvironment(
                environmentVariable("WAYLAND_DISPLAY"), environmentVariable("DISPLAY"), environmentVariable("XDG_SESSION_TYPE"),
            ),
        ))
        process = started
        started.stdin.close()
        val status = owner.async {
            started.stdout.readBytes(64).decodeToString().trim().toIntOrNull()
                ?: error("Chrome application guard returned an invalid status.")
        }
        while (!status.isCompleted && !stopRequested()) delay(50)
        if (stopRequested()) return 130
        val chromeStatus = status.await()
        val guardStatus = started.exitCode.await()
        check(guardStatus == 137) { "Chrome application guard did not complete group cleanup." }
        check(chromeStatus == 0) {
            if (chromeStatus == 127) "Chrome executable was not found." else "Chrome application exited with status $chromeStatus."
        }
        return 0
    } catch (caught: Throwable) {
        failure = caught
        throw caught
    } finally {
        withContext(NonCancellable) {
            var cleanupFailure: Throwable? = null
            try {
                process?.closeAndJoin()
            } catch (caught: Throwable) {
                cleanupFailure = caught
            }
            try { client?.close() }
            catch (caught: Throwable) {
                if (cleanupFailure == null) cleanupFailure = caught else cleanupFailure.addSuppressed(caught)
            }
            try { owner.coroutineContext.job.cancelAndJoin() }
            catch (caught: Throwable) {
                if (cleanupFailure == null) cleanupFailure = caught else cleanupFailure.addSuppressed(caught)
            }
            cleanupFailure?.let { caught ->
                val primary = failure
                if (primary == null) throw caught else primary.addSuppressed(caught)
            }
        }
    }
}

internal fun chromeSessionEnvironment(wayland: String?, display: String?, sessionType: String?): Map<String, String> =
    if (!wayland.isNullOrBlank() && display.isNullOrBlank() && sessionType.isNullOrBlank()) {
        mapOf("XDG_SESSION_TYPE" to "wayland")
    } else {
        emptyMap()
    }

private const val chromeGuard = """
"${'$'}@" >/dev/null 2>&1 &
child=${'$'}!
trap '' HUP INT TERM
wait "${'$'}child"
status=${'$'}?
printf '%s\n' "${'$'}status"
kill -TERM 0 2>/dev/null
sleep 1
kill -KILL 0
exit 125
"""
