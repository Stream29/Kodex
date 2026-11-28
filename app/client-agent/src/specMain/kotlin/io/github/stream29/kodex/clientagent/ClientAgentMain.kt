package io.github.stream29.kodex.clientagent

/**
 * Native/JVM CLI entrypoint for `kodex-agent` (`run` and `register` subcommands).
 */
public expect fun main(args: Array<String>)

/**
 * Parses and executes `kodex-agent` CLI arguments, returning the process exit code.
 */
public expect suspend fun runClientAgentCli(
    args: List<String>,
    output: (message: String, error: Boolean) -> Unit = { message, error ->
        if (error) println(message) else println(message)
    },
): Int
