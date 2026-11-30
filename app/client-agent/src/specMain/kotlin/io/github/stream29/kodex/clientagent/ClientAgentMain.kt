package io.github.stream29.kodex.clientagent

/**
 * CLI option set shared by `kodex daemon register` and `kodex daemon run`.
 */
public data class ClientAgentDaemonOptions(
    public val backendUrl: String? = null,
    public val token: String? = null,
    public val envId: String? = null,
    public val displayName: String? = null,
    public val expectedBackendInstanceId: String? = null,
    public val hostname: String? = null,
    public val configPath: String? = null,
    public val allowInsecureLocal: Boolean = false,
    public val reconnectDelayMillis: Long? = null,
) {
    override fun toString(): String =
        "ClientAgentDaemonOptions(" +
            "backendUrl=$backendUrl, " +
            "token=${if (token != null) "<redacted>" else "null"}, " +
            "envId=$envId, " +
            "displayName=$displayName, " +
            "expectedBackendInstanceId=$expectedBackendInstanceId, " +
            "hostname=$hostname, " +
            "configPath=$configPath, " +
            "allowInsecureLocal=$allowInsecureLocal, " +
            "reconnectDelayMillis=$reconnectDelayMillis" +
            ")"
}

/**
 * Validates and persists Client Agent daemon registration (`~/.kodex/daemon.yml`),
 * returning the process exit code.
 */
public expect suspend fun executeClientAgentRegister(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): Int

/**
 * Runs the Client Agent outbound WebSocket daemon (`kodex daemon run`),
 * returning the process exit code.
 */
public expect suspend fun executeClientAgentRun(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): Int

/**
 * Parses and executes `kodex daemon` subcommand arguments (`register` and `run`),
 * returning the process exit code.
 */
public expect suspend fun runClientAgentCli(
    args: List<String>,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): Int
