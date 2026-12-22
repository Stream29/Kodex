package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.shellclient.RawProcessCommand
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class DaemonServiceStatus(
    val manager: String,
    val name: String,
    @SerialName("definition_path") val definitionPath: String? = null,
    @SerialName("definition_present") val definitionPresent: Boolean? = null,
    val present: Boolean? = null,
    val state: String = "unknown",
    val reason: String? = null,
)

internal fun windowsSchtasksExecutable(env: (String) -> String?): String =
    Path(env("SystemRoot") ?: "C:\\Windows", "System32", "schtasks.exe").toString()

internal suspend fun observeDaemonService(
    platform: OsPlatform,
    home: Path?,
    env: (String) -> String?,
): DaemonServiceStatus {
    val definition = when (platform) {
        OsPlatform.Macos -> home?.let(::daemonPlist)
        OsPlatform.Linux -> home?.let(::daemonUnitFile)
        OsPlatform.Windows -> null
    }
    val service = when (platform) {
        OsPlatform.Macos -> DaemonServiceStatus("launchd", DaemonLaunchAgent)
        OsPlatform.Linux -> DaemonServiceStatus("systemd", DaemonSystemdUnit)
        OsPlatform.Windows -> DaemonServiceStatus("schtasks", DaemonWindowsTask)
    }.copy(definitionPath = definition?.toString(), definitionPresent = definition?.let { filePresent(it) })
    if (platform != OsPlatform.Windows && home == null) return service.copy(reason = "home_unavailable")
    return try {
        withTimeoutOrNull(2_000L) {
            // The timeout scope owns the client, including startup, pipe readers and cancellation cleanup.
            ShellClient().use { client ->
                val executable: String
                val arguments: List<String>
                when (platform) {
                    OsPlatform.Macos -> {
                        executable = "/bin/launchctl"
                        val uid = client.query("/usr/bin/id", listOf("-u"))
                        val user = uid.text?.trim()?.toUIntOrNull()
                        if (uid.exit != 0 || user == null) return@use service.copy(reason = "query_failed")
                        arguments = listOf("print", "gui/$user/$DaemonLaunchAgent")
                    }
                    OsPlatform.Linux -> {
                        executable = if (filePresent(Path("/usr/bin/systemctl")) == false) "/bin/systemctl" else "/usr/bin/systemctl"
                        arguments = listOf("--user", "--no-pager", "show", DaemonSystemdUnit, "--property=LoadState,ActiveState,SubState")
                    }
                    OsPlatform.Windows -> {
                        executable = windowsSchtasksExecutable(env)
                        arguments = listOf("/Query", "/TN", DaemonWindowsTask, "/FO", "CSV", "/NH")
                    }
                }
                if (filePresent(Path(executable)) == false) return@use service.copy(reason = "manager_missing")
                val reply = client.query(executable, arguments)
                val text = reply.text ?: return@use service.copy(reason = "unrecognized_output")
                when {
                    platform == OsPlatform.Macos && reply.exit != 0 &&
                        text.lineSequence().any { it.startsWith("Could not find service \"$DaemonLaunchAgent\" in domain") } ->
                        service.copy(present = false)
                    platform == OsPlatform.Linux && text.lineSequence().any { it == "LoadState=not-found" } ->
                        service.copy(present = false)
                    reply.exit != 0 -> service.copy(reason = "query_failed")
                    platform == OsPlatform.Linux -> service.systemd(text)
                    platform == OsPlatform.Macos -> service.launchd(text)
                    else -> service.windowsTask(text)
                }
            }
        } ?: service.copy(reason = "timeout")
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        service.copy(reason = "query_failed")
    } catch (_: Exception) {
        service.copy(reason = "query_failed")
    }
}

private class QueryReply(val exit: Int, val text: String?)

private suspend fun ShellClient.query(executable: String, arguments: List<String>): QueryReply {
    val command = RawProcessCommand(executable, arguments, environment = OneShotScrubbedEnv)
    return start(command).use { process ->
        process.closeStdin()
        val exit = process.exitCode.await()
        val limit = 64 * 1024
        val slice = process.stdout.read(offset = 0uL, limit = limit.toUInt())
        // Never parse partial diagnostics or include command output in the status document.
        val text = if (slice.omittedByteCount == 0uL && slice.totalByteCount <= limit.toULong()) {
            slice.renderedBytes().decodeToString()
        } else null
        QueryReply(exit, text)
    }
}

private fun DaemonServiceStatus.systemd(text: String): DaemonServiceStatus {
    val fields = text.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
    when (fields["LoadState"]) {
        "loaded", "masked", "error", "bad-setting", "merged" -> Unit
        else -> return copy(reason = "unrecognized_output")
    }
    val state = when (fields["ActiveState"]) {
        "active" -> when (fields["SubState"]) {
            "running" -> "running"
            "exited", "dead" -> "stopped"
            else -> null
        }
        "failed" -> "failed"
        "inactive" -> "stopped"
        "activating", "deactivating", "reloading", "refreshing", "maintenance" -> "transitioning"
        else -> null
    }
    return registered(state)
}

private fun DaemonServiceStatus.launchd(text: String): DaemonServiceStatus {
    // launchctl indents direct service properties once; nested dictionaries also contain "state".
    val raw = text.lineSequence().firstOrNull { it.startsWith("\tstate = ") }?.substringAfter(" = ")?.trim()
    return registered(when (raw) {
        "running" -> "running"
        "not running", "waiting", "exited" -> "stopped"
        "spawn scheduled", "spawned", "starting", "stopping", "throttled" -> "transitioning"
        "failed" -> "failed"
        else -> null
    })
}

private fun DaemonServiceStatus.registered(state: String?): DaemonServiceStatus =
    if (state == null) copy(present = true, reason = "unrecognized_output")
    else copy(present = true, state = state)

private fun DaemonServiceStatus.windowsTask(text: String): DaemonServiceStatus {
    val fields = csvRow(text.trimEnd('\r', '\n').removePrefix("\uFEFF"))
    if (fields?.size != 3 || !fields[0].removePrefix("\\").equals(DaemonWindowsTask, ignoreCase = true)) {
        return registered(null)
    }
    return registered(when (fields[2].trim().uppercase()) {
        "RUNNING" -> "running"
        "READY", "DISABLED" -> "stopped"
        "QUEUED" -> "transitioning"
        else -> null // Localized status text is not reliable evidence of failure.
    })
}

/** One /FO CSV /NH record, including quoted commas, newlines and doubled quotes. */
private fun csvRow(text: String): List<String>? {
    val fields = mutableListOf<String>()
    var index = 0
    while (true) {
        val value = StringBuilder()
        if (text.getOrNull(index) == '"') {
            index++
            while (true) {
                val char = text.getOrNull(index++) ?: return null
                if (char == '"') {
                    if (text.getOrNull(index) != '"') break
                    index++
                }
                value.append(char)
            }
        } else {
            while (index < text.length && text[index] != ',') {
                if (text[index] in "\"\r\n") return null
                value.append(text[index++])
            }
        }
        fields.add(value.toString())
        if (index == text.length) return fields
        if (text[index++] != ',') return null
    }
}
