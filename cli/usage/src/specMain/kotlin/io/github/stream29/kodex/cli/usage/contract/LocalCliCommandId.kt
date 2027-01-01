package io.github.stream29.kodex.cli.usage.contract

private const val loginSynopsis = "[--backend-url URL] [--token TOKEN | --login USERNAME_OR_EMAIL [--password | --file PATH | --stdin]]"

/** Client commands in help order, including local single-binary installation maintenance under the `launcher` namespace. */
public enum class LocalCliCommandId(command: String, synopsis: String = "") {
    Launcher("launcher", "(status | update [--backend-url URL] | clean | bind-volume --receipt-sha256 SHA256)"),
    Tui("tui"),
    ConfigLogin("config login", "$loginSynopsis [--config PATH]"),
    ConfigStatus("config status", "[--config PATH]"),
    ConfigLogout("config logout", "[--config PATH]"),
    DaemonRegister("daemon register", "$loginSynopsis [--env-id ID] [--name NAME] [--scope user|tenant]"),
    DaemonRun("daemon run", "[--env-id ID] [--name NAME] [--config PATH]"),
    DaemonStatus("daemon status", "[--config PATH] [--json]"),
    DaemonEnroll("daemon enroll", "--backend-url URL --token TOKEN [--scope user|tenant] [--name NAME] [--foreground]"),
    ;

    public val path: List<String> = command.split(' ')
    public val commandLine: String = "kodex $command $synopsis".trimEnd()
}
