package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.parameters.groups.mutuallyExclusiveOptions
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.groups.required
import com.github.ajalt.clikt.parameters.groups.single
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.switch

/** Operator-only commands for reading or replacing the complete backend settings snapshot. */
public class SettingsCommand : KodexGroupCommand(
    "settings",
    "Read or replace backend settings (requires Operator access).",
    SettingsGetCommand(),
    SettingsSetCommand(),
    isToolGroup = true,
)

public class SettingsGetCommand : KodexToolLeafCommand(
    "get",
    "Print the full backend settings JSON, including embedded MCP credentials. Keep the output private.",
)

public class SettingsSetCommand : KodexToolLeafCommand(
    "set",
    "Replace the full backend settings snapshot if it has not changed since this command read it.",
) {
    public val input: CliPayloadInput<String> by mutuallyExclusiveOptions(
        option("--json", metavar = "JSON", help = "Complete BackendSettings JSON, not a partial update.")
            .convert { CliPayloadInput.Inline(it) },
        option(help = "Read complete BackendSettings JSON from standard input (preferred for credentials).")
            .switch("--stdin" to CliPayloadInput.Stdin),
    ).single().required()
}
