@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlin.time.Instant

/**
 * ShellClient-backed implementation of [SpawnTerminalClient].
 *
 * This client owns one [ShellClient], which owns every process session it
 * creates. The registry and process-session synchronization remain local to
 * this implementation.
 */
public expect class SpawnTerminalToolClient : SpawnTerminalClient {
    public override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>
    public override val hasActiveResidencyClaim: Boolean
    public override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart
    public override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput?
    public override fun close()
}

/**
 * Creates a spawn-terminal client with a dedicated shell client under this scope.
 *
 * [environmentProvider] supplies additional environment variables (such as
 * [KodexAgentIdEnvironmentVariable] and [KodexHomeEnvironmentVariable]) merged
 * onto every spawned shell session.
 */
public expect fun CoroutineScope.SpawnTerminalToolClient(
    settingsProvider: suspend () -> ShellSettings,
    workingDirectoryProvider: suspend () -> Path = { Path(".") },
    environmentProvider: suspend () -> Map<String, String> = { emptyMap() },
): SpawnTerminalToolClient
