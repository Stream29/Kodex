package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import io.github.stream29.kodex.rpc.models.NotificationHookType

/** Scope filter for `kodex hook list`. */
public enum class CliHookListScope { All, Backend, Frontend }

/** Target settings section for `kodex hook add` and `kodex hook remove`. */
public enum class CliHookTargetScope { Backend, Frontend }

/** Operator-only commands for managing notification hooks bound to client-agent environments. */
public class HookCommand : KodexGroupCommand(
    "hook",
    "Manage notification hooks bound to client-agent environments (requires Operator access).",
    HookListCommand(),
    HookAddCommand(),
    HookRemoveCommand(),
    isToolGroup = true,
)

public class HookListCommand : KodexToolLeafCommand(
    "list",
    "List configured notification hooks and their target environments as JSON.",
) {
    public val scope: CliHookListScope by option(
        "--scope",
        metavar = "all|backend|frontend",
        help = "Which hook section to list (default: all).",
    ).convert {
        when (it) {
            "all" -> CliHookListScope.All
            "backend" -> CliHookListScope.Backend
            "frontend" -> CliHookListScope.Frontend
            else -> fail("Choose all, backend, or frontend.")
        }
    }.default(CliHookListScope.All)
}

public class HookAddCommand : KodexToolLeafCommand(
    "add",
    "Add a notification hook bound to a registered client-agent environment by env_name.",
) {
    public val hookName: String by option(
        "--name",
        metavar = "NAME",
        help = "Unique hook name within the selected scope.",
    ).required()

    public val envName: String by option(
        "--env",
        metavar = "ENV_NAME",
        help = "Target client-agent environment name (must match a unique non-revoked environment).",
    ).required()

    public val command: String by option(
        "--command",
        metavar = "COMMAND",
        help = "Shell command executed on the target client-agent with notification JSON on stdin.",
    ).required()

    public val types: List<NotificationHookType> by option(
        "--type",
        metavar = "stop_assistant_message|ask_user_created|stop_unhandled_error",
        help = "Notification event type (repeatable; defaults to all supported types for the scope).",
    ).convert {
        when (it) {
            "stop_assistant_message" -> NotificationHookType.StopAssistantMessage
            "ask_user_created" -> NotificationHookType.AskUserCreated
            "stop_unhandled_error" -> NotificationHookType.StopUnhandledError
            else -> fail("Choose stop_assistant_message, ask_user_created, or stop_unhandled_error.")
        }
    }.multiple()

    public val scope: CliHookTargetScope by option(
        "--scope",
        metavar = "backend|frontend",
        help = "Settings section to update (default: backend).",
    ).convert {
        when (it) {
            "backend" -> CliHookTargetScope.Backend
            "frontend" -> CliHookTargetScope.Frontend
            else -> fail("Choose backend or frontend.")
        }
    }.default(CliHookTargetScope.Backend)
}

public class HookRemoveCommand : KodexToolLeafCommand(
    "remove",
    "Remove a configured notification hook by name.",
) {
    public val hookName: String by option(
        "--name",
        metavar = "NAME",
        help = "Name of the hook to remove.",
    ).required()

    public val scope: CliHookTargetScope by option(
        "--scope",
        metavar = "backend|frontend",
        help = "Settings section to update (default: backend).",
    ).convert {
        when (it) {
            "backend" -> CliHookTargetScope.Backend
            "frontend" -> CliHookTargetScope.Frontend
            else -> fail("Choose backend or frontend.")
        }
    }.default(CliHookTargetScope.Backend)
}
