package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.time.Duration.Companion.seconds

internal data class EnrollShellOutcome(
    val exitCode: Int?,
    val output: String,
)

internal fun interface EnrollShellRunner {
    suspend fun run(shell: ResolvedShellSpec, command: String): EnrollShellOutcome
}

public actual suspend fun executeClientAgentEnroll(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int = executeClientAgentEnrollInternal(
    options = options,
    output = output,
    env = env,
    runForeground = { daemonOpts, out, e -> executeClientAgentRun(daemonOpts, protocolVersion, out, e) },
)

internal suspend fun executeClientAgentEnrollInternal(
    options: ClientAgentEnrollOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)? = null,
    httpClient: HttpClient? = null,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    osPlatform: OsPlatform = currentOsPlatform(),
    shellRunner: EnrollShellRunner? = null,
    runForeground: suspend (ClientAgentDaemonOptions, (String, Boolean) -> Unit, ((String) -> String?)?) -> Int =
        { _, _, _ -> error("Foreground daemon runner was not supplied.") },
): Int {
    val effectiveEnv = env ?: ::environmentVariable
    val secrets = mutableListOf<String>()
    return try {
        val cleanToken = options.enrollmentToken.trim()
        require(cleanToken.isNotEmpty() && cleanToken.none { it.isWhitespace() || it.isISOControl() }) {
            "Enrollment token must be non-blank and must not contain whitespace."
        }
        secrets += cleanToken
        val allowInsecureLoopback = allowDaemonLoopback(options.allowInsecureLocal, effectiveEnv)
        val endpoint = validateBackendEndpoint(options.backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true)
        val normalizedName = normalizeOptionalEnvironmentDisplayName(options.displayName)
        val hostname = options.hostname?.trim()?.takeIf { it.isNotEmpty() } ?: defaultHostname()
        require(hostname.isNotBlank()) { "Hostname must not be blank." }

        val configPath = options.configPath?.trim()?.takeIf { it.isNotEmpty() }?.let(::Path)
            ?: defaultKodexAuthFile(effectiveEnv)

        val redeemed = redeemEnrollmentToken(
            httpClient = httpClient,
            httpBaseUrl = endpoint.httpBaseUrl,
            request = EnvironmentEnrollmentRedeemRequest(
                enrollmentToken = cleanToken,
                displayName = normalizedName,
                hostname = hostname,
                osPlatform = osPlatform,
            ),
        )
        secrets += redeemed.agentToken
        secrets += redeemed.clientToken

        val savedConfig = ClientAgentConfig(
            backendUrl = endpoint.httpBaseUrl,
            token = redeemed.agentToken,
            environmentId = redeemed.environmentId,
            displayName = redeemed.displayName,
            hostname = hostname,
            osPlatform = osPlatform,
            allowInsecureLoopback = allowInsecureLoopback,
            agentConfigFile = configPath,
        )
        ClientAgentConfigStore.saveEnrolledToFileSystem(configPath, savedConfig, redeemed.clientToken, fileSystem)
        output(
            "Enrolled environment '${savedConfig.displayName}' and saved configuration to $configPath",
            false,
        )

        if (options.foreground) {
            return runForeground(
                ClientAgentDaemonOptions(
                    configPath = configPath.toString(),
                    allowInsecureLocal = allowInsecureLoopback,
                ),
                output,
                effectiveEnv,
            )
        }

        val runner = shellRunner ?: defaultEnrollShellRunner()
        installAndStartDaemonService(
            osPlatform = osPlatform,
            configPath = configPath,
            kodexBin = resolveKodexBinaryPath(options.kodexBin, osPlatform, effectiveEnv),
            explicitConfigPath = options.configPath?.trim()?.takeIf { it.isNotEmpty() } != null,
            fileSystem = fileSystem,
            env = effectiveEnv,
            runner = runner,
            output = output,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        output("Error: ${(failure.message ?: "Invalid enrollment configuration.").redactClientAgentCredentials(secrets)}", true)
        1
    } catch (failure: IllegalStateException) {
        output("Error: ${(failure.message ?: "Enrollment failed.").redactClientAgentCredentials(secrets)}", true)
        1
    }
}

private suspend fun redeemEnrollmentToken(
    httpClient: HttpClient?,
    httpBaseUrl: String,
    request: EnvironmentEnrollmentRedeemRequest,
): EnvironmentEnrollmentRedeemResponse = withCloudAuthHttp(httpClient) { client ->
    val endpoint = "${httpBaseUrl.trimEnd('/')}$EnvironmentEnrollmentRedeemPath"
    val reply = client.postCloudAuthJson(
        endpoint = endpoint,
        operation = "Enrollment",
        serializer = EnvironmentEnrollmentRedeemRequest.serializer(),
        payload = request,
        secrets = listOf(request.enrollmentToken),
    )
    if (reply.status != 200) {
        reply.reject(
            summary = when (reply.status) {
                401 -> "The enrollment token was not accepted."
                403 -> "The backend refused access to the enrollment service."
                429 -> "Too many enrollment attempts. Try again later."
                else -> "The backend rejected the enrollment request."
            },
        )
    }
    reply.decode(EnvironmentEnrollmentRedeemResponse.serializer())
}

private fun resolveKodexBinaryPath(
    explicit: String?,
    osPlatform: OsPlatform,
    env: (String) -> String?,
): Path {
    explicit?.trim()?.takeIf { it.isNotEmpty() }?.let { return Path(it) }
    env("KODEX_LAUNCHER_BIN")?.takeIf { it.isNotBlank() }?.let { return Path(it) }
    currentNativeExecutablePath()?.let { return Path(it) }
    val home = homeDirectory(env)
    return when (osPlatform) {
        OsPlatform.Windows -> {
            val localAppData = env("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
            if (localAppData != null) Path(localAppData, "kodex", "bin", "kodex.exe")
            else Path(home, "AppData", "Local", "kodex", "bin", "kodex.exe")
        }
        OsPlatform.Linux, OsPlatform.Macos -> Path(home, ".local", "bin", "kodex")
    }
}

private fun homeDirectory(env: (String) -> String?): Path =
    daemonUserHome(env) ?: error("User home directory was not found.")

internal const val DaemonSystemdUnit = "kodex-daemon.service"
internal const val DaemonLaunchAgent = "io.github.stream29.kodex.daemon"
internal const val DaemonWindowsTask = "KodexDaemon"
internal fun daemonUnitFile(home: Path) = Path(home, ".config", "systemd", "user", DaemonSystemdUnit)
internal fun daemonPlist(home: Path) = Path(home, "Library", "LaunchAgents", "$DaemonLaunchAgent.plist")
internal fun daemonMacLog(home: Path, stream: String) = Path(home, "Library", "Logs", "kodex-daemon.$stream.log")
internal fun daemonFallbackLog(home: Path) = Path(home, ".kodex", "log", "daemon-service.log")

private suspend fun installAndStartDaemonService(
    osPlatform: OsPlatform,
    configPath: Path,
    kodexBin: Path,
    explicitConfigPath: Boolean,
    fileSystem: CoroutineFileSystem,
    env: (String) -> String?,
    runner: EnrollShellRunner,
    output: (String, Boolean) -> Unit,
): Int {
    val home = homeDirectory(env)
    val configFlag = if (explicitConfigPath) " --config ${posixSingleQuote(configPath.toString())}" else ""
    return when (osPlatform) {
        OsPlatform.Linux -> {
            val shell = ResolvedShellSpec("sh", ShellKind.Sh, "/bin/sh")
            val systemdAvailable = runner.run(shell, "command -v systemctl >/dev/null 2>&1 && systemctl --user show-environment >/dev/null 2>&1").exitCode == 0
            if (systemdAvailable) {
                val unitFile = daemonUnitFile(home)
                fileSystem.createDirectories(checkNotNull(unitFile.parent))
                val execCmd = "exec ${posixSingleQuote(kodexBin.toString())} daemon run$configFlag"
                val unitContents = """
                    [Unit]
                    Description=Kodex Client Agent Daemon
                    After=network-online.target

                    [Service]
                    Type=simple
                    ExecStart=/bin/sh -lc ${posixSingleQuote(execCmd)}
                    Restart=always
                    RestartSec=3

                    [Install]
                    WantedBy=default.target
                """.trimIndent() + "\n"
                fileSystem.writeString(unitFile, unitContents)
                val startRes = runner.run(
                    shell,
                    "systemctl --user daemon-reload && systemctl --user enable $DaemonSystemdUnit && systemctl --user restart $DaemonSystemdUnit",
                )
                if (startRes.exitCode == 0) {
                    output("Installed and started systemd user service $DaemonSystemdUnit ($unitFile).", false)
                    return 0
                }
                output("Warning: systemd user service start failed (${startRes.output.trim()}); falling back to background daemon.", true)
            }
            launchPosixBackgroundDaemon(shell, home, kodexBin, configFlag, fileSystem, runner, output)
        }
        OsPlatform.Macos -> {
            val shell = ResolvedShellSpec("sh", ShellKind.Sh, "/bin/sh")
            val plistFile = daemonPlist(home)
            val stdout = daemonMacLog(home, "stdout")
            val stderr = daemonMacLog(home, "stderr")
            fileSystem.createDirectories(checkNotNull(plistFile.parent))
            fileSystem.createDirectories(checkNotNull(stdout.parent))
            val loginShell = resolveMacosDaemonLoginShell(env)
            val execCmd = buildMacosDaemonExecCommand(kodexBin, configFlag)
            val plist = buildString {
                appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
                appendLine("""<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""")
                appendLine("""<plist version="1.0">""")
                appendLine("""<dict>""")
                appendLine("""    <key>Label</key>""")
                appendLine("""    <string>$DaemonLaunchAgent</string>""")
                appendLine("""    <key>ProgramArguments</key>""")
                appendLine("""    <array>""")
                appendLine("""        <string>${xmlEscape(loginShell)}</string>""")
                appendLine("""        <string>-lc</string>""")
                appendLine("""        <string>${xmlEscape(execCmd)}</string>""")
                appendLine("""    </array>""")
                appendLine("""    <key>RunAtLoad</key>""")
                appendLine("""    <true/>""")
                appendLine("""    <key>KeepAlive</key>""")
                appendLine("""    <true/>""")
                appendLine("""    <key>StandardOutPath</key>""")
                appendLine("""    <string>${xmlEscape(stdout.toString())}</string>""")
                appendLine("""    <key>StandardErrorPath</key>""")
                appendLine("""    <string>${xmlEscape(stderr.toString())}</string>""")
                appendLine("""</dict>""")
                appendLine("""</plist>""")
            }
            fileSystem.writeString(plistFile, plist)
            val uidRes = runner.run(
                shell,
                "uid=${'$'}(id -u); launchctl bootout \"gui/${'$'}uid/$DaemonLaunchAgent\" >/dev/null 2>&1 || true; " +
                    "launchctl bootstrap \"gui/${'$'}uid\" ${posixSingleQuote(plistFile.toString())} && " +
                    "launchctl kickstart -k \"gui/${'$'}uid/$DaemonLaunchAgent\"",
            )
            if (uidRes.exitCode == 0) {
                output("Installed and started LaunchAgent $DaemonLaunchAgent ($plistFile).", false)
                return 0
            }
            output("Warning: launchctl bootstrap failed (${uidRes.output.trim()}); falling back to background daemon.", true)
            launchPosixBackgroundDaemon(shell, home, kodexBin, configFlag, fileSystem, runner, output)
        }
        OsPlatform.Windows -> {
            val shell = ResolvedShellSpec("powershell", ShellKind.PowerShell, "powershell.exe")
            val argsList = buildList {
                add("daemon")
                add("run")
                add(DaemonAutoUpdateHandoffFlag)
                if (explicitConfigPath) {
                    add("--config")
                    add(configPath.toString())
                }
            }
            val psArgs = argsList.joinToString(", ") { psSingleQuote(it) }
            val exeQuoted = psSingleQuote(kodexBin.toString())
            val trArgs = argsList.joinToString(" ") { if (' ' in it) "\\\"$it\\\"" else it }
            val schRes = runner.run(
                shell,
                "& schtasks /Create /F /SC ONLOGON /TN $DaemonWindowsTask /TR ${psSingleQuote("\"${kodexBin}\" $trArgs")}; " +
                    "if (${'$'}LASTEXITCODE -eq 0) { & schtasks /Run /TN $DaemonWindowsTask }",
            )
            if (schRes.exitCode == 0) {
                output("Installed and started Windows scheduled task $DaemonWindowsTask.", false)
                return 0
            }
            val bgRes = runner.run(
                shell,
                "Start-Process -FilePath $exeQuoted -ArgumentList @($psArgs) -WindowStyle Hidden",
            )
            if (bgRes.exitCode == 0) {
                output("Started Kodex daemon in background on Windows.", false)
                0
            } else {
                output("Error: failed to start Kodex daemon on Windows (${bgRes.output.trim()}).", true)
                1
            }
        }
    }
}

private suspend fun launchPosixBackgroundDaemon(
    shell: ResolvedShellSpec,
    home: Path,
    kodexBin: Path,
    configFlag: String,
    fileSystem: CoroutineFileSystem,
    runner: EnrollShellRunner,
    output: (String, Boolean) -> Unit,
): Int {
    val logFile = daemonFallbackLog(home)
    fileSystem.createDirectories(checkNotNull(logFile.parent))
    val cmd = "nohup ${posixSingleQuote(kodexBin.toString())} daemon run $DaemonAutoUpdateHandoffFlag$configFlag </dev/null >>${posixSingleQuote(logFile.toString())} 2>&1 & echo ${'$'}!"
    val res = runner.run(shell, cmd)
    return if (res.exitCode == 0) {
        val pid = res.output.trim().lineSequence().lastOrNull().orEmpty()
        output("Started Kodex daemon in background (pid=${pid.ifEmpty { "unknown" }}, log=$logFile).", false)
        0
    } else {
        output("Error: failed to launch background Kodex daemon (${res.output.trim()}).", true)
        1
    }
}

private fun defaultEnrollShellRunner(): EnrollShellRunner = EnrollShellRunner { shell, command ->
    coroutineScope {
        val client = ShellClient()
        try {
            val session = client.launchShellCommand(
                shell = shell,
                command = command,
                workingDirectory = Path("."),
                tty = false,
                login = false,
            )
            val exitCode = withTimeoutOrNull(20.seconds) { session.exitCode.await() }
            val text = session.stdout.read(offset = 0uL, limit = 64u * 1024u).renderedBytes().decodeToString()
            EnrollShellOutcome(exitCode = exitCode, output = text)
        } finally {
            runCatching { client.close() }
        }
    }
}

internal fun resolveMacosDaemonLoginShell(env: (String) -> String?): String {
    val raw = env("SHELL")?.trim()?.takeIf(String::isNotEmpty) ?: return "/bin/zsh"
    val name = raw.trimEnd('/').substringAfterLast('/')
    return when (name) {
        "bash" -> "/bin/bash"
        "sh" -> "/bin/sh"
        else -> "/bin/zsh"
    }
}

internal fun buildMacosDaemonExecCommand(kodexBin: Path, configFlag: String): String {
    val execPart = "exec ${posixSingleQuote(kodexBin.toString())} daemon run$configFlag"
    val binDir = parentDirectoryOf(kodexBin.toString()) ?: return execPart
    val quotedDir = posixSingleQuote(binDir)
    return "case \":\$PATH:\" in *:$quotedDir:*) ;; *) export PATH=$quotedDir\"\${PATH:+:\$PATH}\" ;; esac; $execPart"
}

private fun posixSingleQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

private fun psSingleQuote(value: String): String =
    "'" + value.replace("'", "''") + "'"

private fun xmlEscape(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&apos;")
