package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

private val settingsJson = Json { encodeDefaults = true }

internal suspend fun getCliSettings(rpc: GlobalBusiness, writeStdout: (String) -> Unit, writeStderr: (String) -> Unit): Int {
    val current = readSettings(rpc, writeStderr) ?: return 1
    writeStdout(settingsJson.encodeToString(BackendSettings.serializer(), current))
    return 0
}

internal suspend fun setCliSettings(
    command: SettingsSetCommand,
    rpc: GlobalBusiness,
    readStdin: () -> String,
    writeStderr: (String) -> Unit,
): Int {
    val update = try {
        val raw = when (val input = command.input) {
            is CliPayloadInput.Inline -> input.value
            CliPayloadInput.Stdin -> readStdin()
        }
        settingsJson.decodeFromString(BackendSettings.serializer(), raw)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // JSON decoder diagnostics can include raw input with credentials.
        writeStderr("Invalid settings input: provide complete, valid BackendSettings JSON from 'kodex settings get'.")
        return 1
    }
    val expect = readSettings(rpc, writeStderr) ?: return 1
    return if (commitBackendSettingsUpdate(rpc, expect, update, "Retry after running 'kodex settings get'.", writeStderr)) 0 else 1
}

internal suspend fun readSettings(rpc: GlobalBusiness, writeStderr: (String) -> Unit): BackendSettings? =
    try {
        rpc.getSettings()
    } catch (failure: Throwable) {
        if (failure is CancellationException || failure is Error) throw failure
        currentCoroutineContext().ensureActive()
        writeStderr("Could not read backend settings. Check the backend connection and use an Operator credential.")
        null
    }

internal suspend fun commitBackendSettingsUpdate(
    rpc: GlobalBusiness,
    expect: BackendSettings,
    update: BackendSettings,
    conflictHint: String,
    writeStderr: (String) -> Unit,
): Boolean {
    val applied = try {
        rpc.compareAndSetSettings(expect, update)
    } catch (failure: Throwable) {
        if (failure is CancellationException || failure is Error) throw failure
        currentCoroutineContext().ensureActive()
        // RPC errors can contain configuration values, and a transport failure does not imply no write.
        writeStderr(
            "The backend did not confirm the settings update. Check that the settings pass backend validation " +
                "and that you have Operator access. Use 'kodex settings get' to verify the current settings before retrying.",
        )
        return false
    }
    if (!applied) {
        writeStderr("Settings conflict: the backend settings changed during this command; no changes were applied. $conflictHint")
        return false
    }
    return true
}
