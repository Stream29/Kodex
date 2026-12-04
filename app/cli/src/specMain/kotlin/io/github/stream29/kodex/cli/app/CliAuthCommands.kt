package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.validate
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.option

/** Operator commands for managing Cloud Backend OpenAI OAuth credentials (`kodex auth ...`). */
public class AuthCommand : KodexGroupCommand(
    "auth",
    "Manage stored OpenAI OAuth credentials (requires Operator access).",
    AuthListCommand(),
    AuthLoginCommand(),
    AuthUseCommand(),
    AuthRenameCommand(),
    AuthDeleteCommand(),
    isToolGroup = true,
)

public class AuthListCommand : KodexToolLeafCommand(
    "list",
    "List stored OpenAI credentials and the currently active credential ID.",
)

public class AuthLoginCommand : KodexToolLeafCommand(
    "login",
    "Add a new OpenAI credential or re-login an existing credential via Device Code Flow.",
) {
    public val label: String? by option(
        "--label",
        metavar = "LABEL",
        help = "Optional unique label for a newly created OpenAI credential.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Credential label must not be blank.") else trimmed
    }

    public val reloginCredentialId: String? by option(
        "--relogin",
        metavar = "ID",
        help = "Re-authenticate an existing OpenAI credential ID instead of creating a new entry.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Credential ID must not be blank.") else trimmed
    }

    override fun validate() {
        if (label != null && reloginCredentialId != null) {
            throw UsageError("--label cannot be combined with --relogin.")
        }
    }
}

public class AuthUseCommand : KodexToolLeafCommand(
    "use",
    "Select the active OpenAI credential ID, or pass 'none' to clear selection.",
) {
    public val target: String by argument(
        "credential",
        help = "OpenAI credential ID to activate, or 'none' to clear active selection.",
    ).validate {
        if (it.isBlank()) fail("Credential target must not be blank.")
    }
}

public class AuthRenameCommand : KodexToolLeafCommand(
    "rename",
    "Rename an existing OpenAI credential.",
) {
    public val credentialId: String by argument(
        "id",
        help = "OpenAI credential ID.",
    ).validate {
        if (it.isBlank()) fail("Credential ID must not be blank.")
    }

    public val label: String by argument(
        "label",
        help = "New unique label for the credential.",
    ).validate {
        if (it.isBlank()) fail("Credential label must not be blank.")
    }
}

public class AuthDeleteCommand : KodexToolLeafCommand(
    "delete",
    "Delete a stored OpenAI credential without modifying BackendSettings.activeCredentialId.",
) {
    public val credentialId: String by argument(
        "id",
        help = "OpenAI credential ID to delete.",
    ).validate {
        if (it.isBlank()) fail("Credential ID must not be blank.")
    }
}
