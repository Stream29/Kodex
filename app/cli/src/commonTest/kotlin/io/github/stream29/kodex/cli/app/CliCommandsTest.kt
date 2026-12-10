package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parsers.CommandLineParser
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

val cliCommandsTest by testSuite {
    test("retired local command backend is rejected with actionable migration message") {
        val retiredCases = listOf(
            listOf("backend") to "kodex-cloud-backend",
            listOf("backend", "start") to "kodex-cloud-backend",
            listOf("backend", "status") to "kodex-cloud-backend",
            listOf("backend", "stop") to "kodex-cloud-backend",
            listOf("backend", "reload") to "kodex-cloud-backend",
        )
        for ((arguments, expectedHint) in retiredCases) {
            val messages = mutableListOf<String>()
            val code = dispatchCli(
                arguments = arguments,
                output = { message, error ->
                    assertTrue(error, arguments.toString())
                    messages += message
                },
                withMcpDomains = { _, _ -> fail("Retired command must not query MCP domains: $arguments") },
                execute = { fail("Retired command must not enter runtime: $arguments") },
            )
            assertNotEquals(0, code, arguments.toString())
            assertContains(messages.single(), "retired", ignoreCase = true)
            assertContains(messages.single(), expectedHint)
        }
    }

    test("cloud URL normalization, session preflight classification, and token redaction") {
        assertEquals("https://kodex.example.com", parseCloudBackendUrl("https://kodex.example.com"))
        assertEquals("https://kodex.example.com", parseCloudBackendUrl("https://kodex.example.com/"))
        assertEquals("https://kodex.example.com:8443/sub/path", parseCloudBackendUrl("https://kodex.example.com:8443/sub/path/"))
        assertEquals("http://127.0.0.1:8080", parseCloudBackendUrl("http://127.0.0.1:8080"))
        assertEquals("https://[::1]:8443", parseCloudBackendUrl("https://[::1]:8443/"))

        assertContains(assertNotNull(terminalRejectionMessageForStatus(401)), "HTTP 401")
        assertContains(assertNotNull(terminalRejectionMessageForStatus(403)), "HTTP 403")
        val upgradeMsg = assertNotNull(terminalRejectionMessageForStatus(426))
        assertContains(upgradeMsg, "HTTP 426")
        assertContains(upgradeMsg, BackendBusinessProtocol)
        assertNull(terminalRejectionMessageForStatus(500))

        assertFailsWith<CloudBackendAuthenticationRequiredException> {
            checkCloudBackendSessionResponse(401) { fail("401 must not read body") }
        }
        val forbiddenFailure = assertFailsWith<IllegalStateException> {
            checkCloudBackendSessionResponse(403) { fail("403 must not read body") }
        }
        assertContains(forbiddenFailure.message.orEmpty(), "HTTP 403")
        val upgradeFailure = assertFailsWith<IllegalStateException> {
            checkCloudBackendSessionResponse(426) { fail("426 must not read body") }
        }
        assertContains(upgradeFailure.message.orEmpty(), "HTTP 426")
        assertContains(upgradeFailure.message.orEmpty(), BackendBusinessProtocol)
        checkCloudBackendSessionResponse(200) { """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol"}""" }

        assertEquals("kodex.example.com", cloudBackendDisplayLabel("https://kodex.example.com/"))
        assertEquals("kodex.example.com:8443", cloudBackendDisplayLabel("https://kodex.example.com:8443/sub/path/"))
        assertEquals("[::1]:8443", cloudBackendDisplayLabel("https://[::1]:8443/base"))

        val target = CliBackendTarget(backendUrl = "https://kodex.example.com", token = "secret-device-token")
        assertFalse(target.toString().contains("secret-device-token"))
        assertContains(target.toString(), "<redacted>")

        val isolatedHome = Path(SystemTemporaryDirectory, "kodex-cli-isolated-${Random.nextLong().toULong()}")
        val config = resolveCloudBackendConfig(
            target = CliBackendTarget(token = "cli-token"),
            env = { key -> if (key == KodexBackendUrlEnvironmentVariable) "https://env.example.com/" else null },
            defaultHome = { isolatedHome },
        )
        assertEquals("https://env.example.com", config.backendUrl)
        assertEquals("cli-token", config.token)
        assertFalse(config.toString().contains("cli-token"))

        val missingUrlError = assertFailsWith<IllegalStateException> {
            resolveCloudBackendConfig(target = null, env = { null }, defaultHome = { isolatedHome })
        }
        assertContains(missingUrlError.message.orEmpty(), "kodex config login")
        assertContains(missingUrlError.message.orEmpty(), "--backend-url")
        assertContains(missingUrlError.message.orEmpty(), KodexBackendUrlEnvironmentVariable)

        val missingTokenError = assertFailsWith<IllegalStateException> {
            resolveCloudBackendConfig(
                target = CliBackendTarget(backendUrl = "https://kodex.example.com"),
                env = { null },
                defaultHome = { isolatedHome },
            )
        }
        assertContains(missingTokenError.message.orEmpty(), "kodex config login")
        assertContains(missingTokenError.message.orEmpty(), "--token")
        assertContains(missingTokenError.message.orEmpty(), KodexBackendTokenEnvironmentVariable)
    }

    test("valid TUI, web, app, and cloud options select the exact leaf command after parsing") {
        assertEquals(0, dispatchCli(listOf("tui"), { _, _ -> fail("Unexpected output") }) { leaf ->
            val tui = assertIs<TuiCommand>(leaf)
            assertNull(tui.backend.resolve())
            0
        })
        assertEquals(0, dispatchCli(
            listOf("tui", "--backend-url=https://kodex.example.com:8443/api/", "--token=my-device-token"),
            { _, _ -> fail("Unexpected output") },
        ) { leaf ->
            val tui = assertIs<TuiCommand>(leaf)
            assertEquals(
                CliBackendTarget(backendUrl = "https://kodex.example.com:8443/api", token = "my-device-token"),
                tui.backend.resolve(),
            )
            0
        })
        assertEquals(0, dispatchCli(
            listOf("session", "spawn", "--cwd", "macbook:/Users/stream/work", "--message", "hi"),
            { _, _ -> fail("Unexpected output") },
        ) { leaf ->
            val spawn = assertIs<SessionSpawnCommand>(leaf)
            assertEquals("macbook:/Users/stream/work", spawn.cwd)
            0
        })
        assertEquals(0, dispatchCli(
            listOf("web", "--backend-url=https://kodex.example.com:8443/api/", "--token=my-device-token"),
            { _, _ -> fail("Unexpected output") },
        ) { leaf ->
            val web = assertIs<WebCommand>(leaf)
            assertEquals(
                CliBackendTarget(backendUrl = "https://kodex.example.com:8443/api", token = "my-device-token"),
                web.backend.resolve(),
            )
            0
        })
        assertEquals(0, dispatchCli(listOf("app"), { _, _ -> fail("Unexpected output") }) { leaf ->
            val app = assertIs<AppCommand>(leaf)
            assertEquals(CliAppEngine.Default, app.engine)
            assertNull(app.backend.resolve())
            0
        })
        assertEquals(0, dispatchCli(
            listOf("app", "--engine=chrome", "--backend-url=https://kodex.example.com:8443", "--token=my-device-token"),
            { _, _ -> fail("Unexpected output") },
        ) { leaf ->
            val app = assertIs<AppCommand>(leaf)
            assertEquals(CliAppEngine.Chrome, app.engine)
            assertEquals(
                CliBackendTarget(backendUrl = "https://kodex.example.com:8443", token = "my-device-token"),
                app.backend.resolve(),
            )
            0
        })
        assertEquals(0, dispatchCli(
            listOf("app", "--engine", "system"),
            { _, _ -> fail("Unexpected output") },
        ) { leaf ->
            val app = assertIs<AppCommand>(leaf)
            assertEquals(CliAppEngine.System, app.engine)
            0
        })
    }

    test("help at every level and empty groups never enter runtime or query MCP domains") {
        val paths = listOf(
            emptyList(),
            listOf("tui"),
            listOf("web"),
            listOf("app"),
            listOf("config"), listOf("config", "login"), listOf("config", "status"), listOf("config", "logout"),
            listOf("daemon"), listOf("daemon", "enroll"), listOf("daemon", "register"), listOf("daemon", "run"),
            listOf("environment"), listOf("environment", "list"), listOf("environment", "connect"), listOf("environment", "rename"), listOf("environment", "remove"),
            listOf("terminal"), listOf("terminal", "spawn"), listOf("terminal", "list"), listOf("terminal", "details"),
            listOf("terminal", "read"), listOf("terminal", "write"), listOf("terminal", "kill"),
            listOf("event"), listOf("event", "await"),
            listOf("ask"), listOf("ask", "create"), listOf("ask", "answer"),
            listOf("schedule"), listOf("schedule", "create"), listOf("schedule", "list"),
            listOf("schedule", "update"), listOf("schedule", "delete"),
            listOf("session"), listOf("session", "list"), listOf("session", "spawn"),
            listOf("session", "rename"), listOf("session", "archive"), listOf("session", "unarchive"), listOf("session", "delete"),
            listOf("agent"), listOf("agent", "status"), listOf("agent", "submit"), listOf("agent", "resume"), listOf("agent", "stop"),
            listOf("agent", "fork"), listOf("agent", "compact"), listOf("agent", "clear-pending"),
            listOf("agent", "sql"),
            listOf("acp"), listOf("acp", "envs"), listOf("acp", "client"),
            listOf("acp", "client", "list"), listOf("acp", "client", "add"),
            listOf("acp", "client", "probe"), listOf("acp", "client", "delete"),
            listOf("provider"), listOf("provider", "list"), listOf("provider", "add-codex-api"),
            listOf("provider", "update"), listOf("provider", "delete"), listOf("provider", "test"),
            listOf("provider", "login"), listOf("provider", "routing"),
            listOf("provider", "models"), listOf("provider", "models", "refresh"),
            listOf("search"), listOf("image"),
            listOf("mcp"), listOf("mcp", "list"), listOf("mcp", "status"),
            listOf("mcp", "add"), listOf("mcp", "remove"),
            listOf("mcp", "reconnect"), listOf("mcp", "enable"), listOf("mcp", "disable"),
            listOf("mcp", "login"), listOf("mcp", "logout"),
            listOf("settings"), listOf("settings", "get"), listOf("settings", "set"),
            listOf("tool"), listOf("tool", "list"),
        )
        val cases = paths.flatMap { path -> listOf(path + "-h", path + "--help") } + listOf(
            emptyList(),
            listOf("config"),
            listOf("daemon"),
            listOf("environment"),
            listOf("terminal"),
            listOf("event"),
            listOf("ask"),
            listOf("schedule"),
            listOf("session"),
            listOf("agent"),
            listOf("acp"),
            listOf("acp", "client"),
            listOf("provider"),
            listOf("provider", "models"),
            listOf("mcp"),
            listOf("settings"),
            listOf("tool"),
        )
        for (arguments in cases) {
            val messages = mutableListOf<String>()
            val code = dispatchCli(
                arguments = arguments,
                output = { message, error ->
                    assertFalse(error)
                    messages += message
                },
                withMcpDomains = { _, _ -> fail("Built-in help/group must not query MCP domains: $arguments") },
                execute = { fail("Help must not enter runtime: $arguments") },
            )
            assertEquals(0, code, arguments.toString())
            assertTrue(messages.single().startsWith("Usage: kodex"))
            assertContains(messages.single(), "--help")
            assertContains(messages.single(), "-h")
            if (arguments.take(2) == listOf("agent", "sql")) {
                assertContains(messages.single(), "--schema")
                assertContains(messages.single(), "--stdin")
            }
        }
    }

    test("Agent SQL parses schema and stdin modes") {
        for ((option, input) in listOf("--schema" to AgentSqlInput.Schema, "--stdin" to AgentSqlInput.Stdin)) {
            assertEquals(0, dispatchCli(listOf("agent", "sql", option), { message, _ -> fail(message) }) {
                assertEquals(input, assertIs<AgentSqlCommand>(it).input)
                0
            })
        }
    }

    test("Session fork is not exposed; Agent fork requires an explicit Agent ID") {
        suspend fun help(vararg arguments: String): String {
            val messages = mutableListOf<String>()
            assertEquals(0, dispatchCli(arguments.toList(), { message, error ->
                assertFalse(error)
                messages += message
            }) { fail("Help must not enter runtime") })
            return messages.single()
        }
        val sessionHelp = help("session", "fork", "--help")
        assertTrue(sessionHelp.startsWith("Usage: kodex session ["))
        assertFalse(sessionHelp.lineSequence().any { it.trimStart().startsWith("fork ") })
        assertContains(help("agent", "fork", "--help"), "--agent")
        assertEquals(0, dispatchCli(listOf("agent", "fork", "--agent", "42"), { message, _ -> fail(message) }) {
            assertEquals(AgentId(42), assertIs<AgentForkCommand>(it).agentId)
            0
        })
    }

    test("spawn help distinguishes delegation from independent Sessions and documents their options") {
        suspend fun help(group: String, command: String): String {
            val messages = mutableListOf<String>()
            assertEquals(0, dispatchCli(
                arguments = listOf(group, command, "--help"),
                output = { message, error ->
                    assertFalse(error)
                    messages += message
                },
                withMcpDomains = { _, _ -> fail("Help must not query MCP domains") },
                execute = { fail("Help must not enter runtime") },
            ))
            return messages.single().replace(Regex("\\s+"), " ")
        }

        val spawnHelp = help("session", "spawn")
        assertContains(spawnHelp, "Delegate subtasks with `kodex agent spawn`.")
        assertContains(spawnHelp, "Do not use `kodex session spawn` as a fallback for subagent delegation.")
        assertContains(spawnHelp, "Create an independent Session only when the user explicitly requests one.")
        assertContains(spawnHelp, "For a temporary independent Session, keep the returned `root_agent_id`.")
        assertContains(spawnHelp, "After accepting the result, archive the Session with")
        assertContains(spawnHelp, "kodex session archive --agent <root_agent_id>")

        val agentSpawnHelp = help("agent", "spawn")
        assertContains(agentSpawnHelp, "--request-user-input-mode")
        assertContains(agentSpawnHelp, "ask_user or no_question. Omit to inherit the caller's mode")
        assertContains(agentSpawnHelp, "Use an absolute path or ~ across environments.")

        val archiveHelp = help("session", "archive")
        assertContains(archiveHelp, "Archive the Session while preserving its history.")
        assertContains(archiveHelp, "Any running turn continues.")
        assertContains(archiveHelp, "--agent")
        assertContains(archiveHelp, "Required target root Agent ID.")
        assertFalse(archiveHelp.contains("--session"))
    }

    test("legacy --session option on session commands is rejected statically without touching backend") {
        val legacyCases = listOf(
            listOf("session", "rename", "--session", "1", "--name", "Renamed"),
            listOf("session", "rename", "--session=1", "--name", "Renamed"),
            listOf("session", "archive", "--session", "1"),
            listOf("session", "archive", "--session=1"),
            listOf("session", "unarchive", "--session", "1"),
            listOf("session", "delete", "--session", "1"),
            listOf("session", "delete", "--session=1"),
        )
        for (arguments in legacyCases) {
            val messages = mutableListOf<String>()
            val code = dispatchCli(
                arguments = arguments,
                output = { message, error ->
                    assertTrue(error, arguments.toString())
                    messages += message
                },
                withMcpDomains = { _, _ -> fail("Legacy --session rejection must not query backend: $arguments") },
                execute = { fail("Legacy --session rejection must not enter runtime: $arguments") },
            )
            assertNotEquals(0, code, arguments.toString())
            assertContains(messages.single(), "--session", ignoreCase = true)
            assertContains(messages.single(), "--agent", ignoreCase = true)
        }
        // `--session` as a literal option value (e.g. session name) must not be falsely rejected.
        assertEquals(0, dispatchCli(listOf("session", "rename", "--agent", "7", "--name", "--session"), { msg, _ -> fail(msg) }) { leaf ->
            val rename = assertIs<SessionRenameCommand>(leaf)
            assertEquals(AgentId(7), rename.rootAgentId)
            assertEquals("--session", rename.name)
            0
        })
    }

    test("invalid arguments use stderr and nonzero status without entering runtime") {
        val invalidBackendUrls = listOf(
            "", "ws://127.0.0.1:8080", "wss://kodex.example.com", "ftp://kodex.example.com",
            "https://user:pass@kodex.example.com", "https://kodex.example.com?x=1",
            "https://kodex.example.com#frag", "http://127.0.0.1:0", "http://127.0.0.1:65536",
            "http://127.0.0.1:080", "https://", "https://kodex.example.com/bad path",
        )
        val cases = listOf(
            listOf("--unknown"), listOf("unknown"), listOf("help"), listOf("tui", "extra"),
            listOf("tui", "--unknown"), listOf("tui", "--origin", "http://localhost:18795"),
            listOf("tui", "--backend-home", "/tmp/only-home"),
            listOf("tui", "--token", "   "),
            listOf("tui", "--token", "has space"),
            listOf("web", "extra"),
            listOf("app", "--engine", "invalid"),
            listOf("app", "extra"),
            listOf("config", "login", "--password-stdin"),
            listOf("config", "login", "--password-stdin", "--password", "--username", "admin"),
            listOf("config", "login", "--token", "secret", "--password"),
            listOf("config", "login", "--backend-url", "https://kodex.example.com", "--token", "has space"),
            listOf("config", "login", "--backend-url", "ws://kodex.example.com", "--token", "secret"),
            listOf("config", "status", "--config", "   "),
            listOf("config", "logout", "--config", ""),
            listOf("daemon", "register", "--config", "   "),
            listOf("daemon", "register", "--password-stdin"),
            listOf("daemon", "register", "--token", "secret", "--username", "admin"),
            listOf("daemon", "run", "--password"),
            listOf("daemon", "run", "--reconnect-delay-ms", "0"),
            listOf("daemon", "run", "--reconnect-delay-ms", "-10"),
            listOf("terminal", "write", "AAAAAAAAAAAAAAAAAAAAAA"),
            listOf("terminal", "write", "AAAAAAAAAAAAAAAAAAAAAA", "hello", "--stdin"),
            listOf("terminal", "spawn", "--ttl", "0", "echo hi"),
            listOf("terminal", "spawn", "--yield-ms", "-1", "echo hi"),
            listOf("terminal", "read", "not-a-valid-ref"),
            listOf("terminal", "await", "AAAAAAAAAAAAAAAAAAAAAA"),
            listOf("ask", "get", "0"),
            listOf("schedule", "create", "-d", "ping"),
            listOf("schedule", "create", "-d", "ping", "--delay-seconds", "0"),
            listOf("schedule", "create", "-d", "ping", "--cron", "* * * *"),
            listOf("schedule", "list", "--all", "--agent", "1"),
            listOf("schedule", "list", "--all", "--acp-session", "7"),
            listOf("schedule", "update", "42"),
            listOf("schedule", "update", "42", "--at", "2031-01-01T00:00:00Z", "--delay-seconds", "1"),
            listOf("schedule", "update", "42", "--cron", "* * * *"),
            listOf("agent", "status"), listOf("agent", "status", "--agent", "-1"),
            listOf("agent", "status", "--agent", "0/1"),
            listOf("agent", "status", "--agent", "1", "--url", "http://127.0.0.1:8000"),
            listOf("session", "status"), listOf("agent", "wait"),
            listOf("session", "spawn", "--env-id", "env-macbook"),
            listOf("session", "spawn", "--cwd", ":path"),
            listOf("session", "spawn", "--cwd", "env:"),
            listOf("session", "spawn", "--cwd", "   :path"),
            listOf("session", "spawn", "--cwd", "env:   "),
            listOf("session", "spawn", "--message", "text", "--stdin"),
            listOf("session", "spawn", "--message", ""),
            listOf("session", "spawn", "--provider", "prov-1", "--acp-client", "acp-1"),
            listOf("session", "spawn", "--provider", "   "),
            listOf("session", "spawn", "--acp-client", "   "),
            listOf("session", "spawn", "--acp-client", "acp-1", "--acp-config", "=value"),
            listOf("agent", "spawn", "--message", "text"),
            listOf("agent", "spawn", "--name", "child"),
            listOf("agent", "spawn", "--name", " ", "--message", "text"),
            listOf("agent", "spawn", "--name", "child", "--message", "  "),
            listOf("agent", "spawn", "--name", "child", "--message", "text", "--stdin"),
            listOf("agent", "spawn", "--name", "child", "--message", "text", "--request-user-input-mode", "invalid"),
            listOf("agent", "spawn", "--name", "child", "--message", "text", "--agent", "0"),
            listOf("agent", "spawn", "--name", "child", "--message", "text", "--provider", "prov-1", "--acp-client", "acp-1"),
            listOf("agent", "spawn", "--name", "child", "--message", "text", "--provider", "   "),
            listOf("agent", "spawn", "--name", "child", "--message", "text", "--acp-client", "   "),
            listOf("agent", "spawn", "--name", "child", "--message", "text", "--acp-client", "acp-1", "--acp-config", "=value"),
            listOf("agent", "submit", "--agent", "0"),
            listOf("agent", "submit", "--agent", "0", "--message", "text", "--stdin"),
            listOf("agent", "resume"), listOf("agent", "stop"),
            listOf("agent", "complete", "--agent", "-1"),
            listOf("ask", "answer", "1", "--agent", "0", "--json", "{}", "--stdin"),
            listOf("session", "rename", "--agent", "0", "--name", "  "),
            listOf("session", "delete", "--agent", "0", "--yes"),
            listOf("session", "archive"), listOf("session", "delete"), listOf("session", "unarchive"),
            listOf("session", "fork"), listOf("session", "fork", "--session", "0"),
            listOf("agent", "fork"), listOf("agent", "fork", "0"),
            listOf("agent", "fork", "--session", "0"), listOf("agent", "fork", "--agent", "-1"),
            listOf("agent", "fork", "--agent", "0", "--until", "5"),
            listOf("agent", "revert", "--agent", "0"), listOf("agent", "settings"), listOf("agent", "compact"),
            listOf("agent", "sql"), listOf("agent", "sql", "--stdin", "--schema"),
            listOf("agent", "sql", "--schema", "--agent", "0"),
            listOf("search"),
            listOf("search", "--domain", "kotlinlang.org"),
            listOf("search", "-q", "kotlin", "--stdin"),
            listOf("@not-an-argument-file"),
        ) + invalidBackendUrls.flatMap { badUrl ->
            listOf(
                listOf("tui", "--backend-url", badUrl),
                listOf("session", "list", "--backend-url", badUrl),
            )
        }
        for (arguments in cases) {
            val messages = mutableListOf<String>()
            val code = dispatchCli(arguments, { message, error ->
                assertTrue(error, arguments.toString())
                messages += message
            }) { fail("Invalid input must not enter runtime: $arguments") }
            assertNotEquals(0, code, arguments.toString())
            assertContains(messages.single(), "Usage: kodex")
            assertContains(messages.single(), "Error:")
        }

        for (unknownSubcommand in listOf(
            listOf("unknown"),
            listOf("session", "fork"),
            listOf("agent", "history"),
        )) {
            val messages = mutableListOf<String>()
            val code = dispatchCli(unknownSubcommand, { message, error ->
                assertTrue(error, unknownSubcommand.toString())
                messages += message
            }) { fail("Unknown subcommand must not enter runtime: $unknownSubcommand") }
            assertNotEquals(0, code, unknownSubcommand.toString())
            assertContains(messages.single(), "no such subcommand", ignoreCase = true)
            assertFalse(messages.single().contains("got unexpected extra arguments"), messages.single())
        }
    }

    test("dynamic MCP server domains mount at top level and print inputSchema in tool --help while reserved names win") {
        val githubTools = listOf(
            McpCatalogTool(
                serverName = "github",
                serverInstructions = "GitHub repository tools.",
                toolName = "create_issue",
                description = "Create a GitHub issue.",
                inputSchema = ObjectPropertyDefinition(
                    properties = mapOf("title" to StringPropertyDefinition(description = "Issue title")),
                    required = listOf("title"),
                ),
            ),
        )
        val conflictingTools = listOf(
            McpCatalogTool(
                serverName = "search",
                toolName = "shadow",
                description = "Must never shadow built-in kodex search.",
                inputSchema = ObjectPropertyDefinition(),
            ),
            McpCatalogTool(
                serverName = "config",
                toolName = "shadow",
                description = "Must never shadow built-in kodex config.",
                inputSchema = ObjectPropertyDefinition(),
            ),
            McpCatalogTool(
                serverName = "daemon",
                toolName = "shadow",
                description = "Must never shadow built-in kodex daemon.",
                inputSchema = ObjectPropertyDefinition(),
            ),
            McpCatalogTool(
                serverName = "environment",
                toolName = "shadow",
                description = "Must never shadow built-in kodex environment.",
                inputSchema = ObjectPropertyDefinition(),
            ),
        )
        val withMcp: suspend (CliBackendTarget?, suspend (List<McpServerDomainCommand>) -> Int) -> Int = { _, block ->
            block(
                listOf(
                    McpServerDomainCommand("github", "GitHub repository tools.", githubTools),
                    McpServerDomainCommand("search", "", listOf(conflictingTools[0])),
                    McpServerDomainCommand("config", "", listOf(conflictingTools[1])),
                    McpServerDomainCommand("daemon", "", listOf(conflictingTools[2])),
                    McpServerDomainCommand("environment", "", listOf(conflictingTools[3])),
                ),
            )
        }

        val domainHelp = mutableListOf<String>()
        assertEquals(0, dispatchCli(listOf("github", "--help"), { msg, err ->
            assertFalse(err)
            domainHelp += msg
        }, withMcpDomains = withMcp) { fail("Help must not execute") })
        assertContains(domainHelp.single(), "GitHub repository tools.")
        assertContains(domainHelp.single(), "create_issue")

        val toolHelp = mutableListOf<String>()
        assertEquals(0, dispatchCli(listOf("github", "create_issue", "--help"), { msg, err ->
            assertFalse(err)
            toolHelp += msg
        }, withMcpDomains = withMcp) { fail("Help must not execute") })
        assertContains(toolHelp.single(), "Input JSON Schema:")
        assertContains(toolHelp.single(), "\"title\"")

        var invokedTool: McpServerToolCommand? = null
        assertEquals(0, dispatchCli(
            listOf("github", "create_issue", "--json", """{"title":"Bug"}"""),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = withMcp,
        ) { leaf ->
            invokedTool = assertIs<McpServerToolCommand>(leaf)
            0
        })
        assertEquals("github", assertNotNull(invokedTool).tool.serverName)
        assertEquals("create_issue", assertNotNull(invokedTool).tool.toolName)

        val unknownToolErrors = mutableListOf<String>()
        assertNotEquals(
            0,
            dispatchCli(
                listOf("github", "nonexistent_tool"),
                { msg, err ->
                    assertTrue(err)
                    unknownToolErrors += msg
                },
                withMcpDomains = withMcp,
            ) { fail("Unknown MCP tool must not execute") },
        )
        assertContains(unknownToolErrors.single(), "no such subcommand", ignoreCase = true)
        assertFalse(unknownToolErrors.single().contains("got unexpected extra arguments"), unknownToolErrors.single())

        var invokedSearch: SearchCommand? = null
        assertEquals(0, dispatchCli(
            listOf("search", "-q", "kotlin"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in search must not even query MCP domains") },
        ) { leaf ->
            invokedSearch = assertIs<SearchCommand>(leaf)
            0
        })
        assertEquals(listOf("kotlin"), assertNotNull(invokedSearch).queries)

        // Built-in config and daemon commands NEVER enter withMcpDomains so they work completely offline.
        assertEquals(0, dispatchCli(
            listOf("config", "status", "--config", "/tmp/isolated-auth.yml"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in config must NEVER query MCP domains") },
        ) { leaf ->
            val status = assertIs<ConfigStatusCommand>(leaf)
            assertEquals("/tmp/isolated-auth.yml", status.configPath)
            0
        })
        assertEquals(0, dispatchCli(
            listOf("daemon", "register", "--backend-url", "https://kodex.example.com", "--token", "tok", "--env-id", "env-1", "--name", "Node 1", "--config", "/tmp/isolated-auth.yml"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in daemon must NEVER query MCP domains") },
        ) { leaf ->
            val reg = assertIs<DaemonRegisterCommand>(leaf)
            assertEquals("env-1", reg.daemon.envId)
            assertEquals("/tmp/isolated-auth.yml", reg.daemon.configPath)
            0
        })
        assertEquals(0, dispatchCli(
            listOf("environment", "list"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in environment must NEVER query MCP domains") },
        ) { leaf ->
            assertIs<EnvironmentListCommand>(leaf)
            0
        })
        assertEquals(0, dispatchCli(
            listOf("daemon", "enroll", "--backend-url", "https://kodex.example.com", "--token", "enr_tok", "--name", "Node 1", "--foreground"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in daemon must NEVER query MCP domains") },
        ) { leaf ->
            val enroll = assertIs<DaemonEnrollCommand>(leaf)
            assertEquals("enr_tok", enroll.token)
            assertEquals("Node 1", enroll.displayName)
            assertTrue(enroll.foreground)
            0
        })
        assertEquals(0, dispatchCli(
            listOf("environment", "connect", "--name", "Work Laptop", "--foreground"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in environment must NEVER query MCP domains") },
        ) { leaf ->
            val connect = assertIs<EnvironmentConnectCommand>(leaf)
            assertEquals("Work Laptop", connect.displayName)
            assertTrue(connect.foreground)
            0
        })
        assertEquals(0, dispatchCli(
            listOf("environment", "rename", "OldBox", "NewBox"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in environment must NEVER query MCP domains") },
        ) { leaf ->
            val rename = assertIs<EnvironmentRenameCommand>(leaf)
            assertEquals("OldBox", rename.currentName)
            assertEquals("NewBox", rename.newName)
            0
        })
        assertEquals(0, dispatchCli(
            listOf("environment", "remove", "OldBox"),
            { _, _ -> fail("Unexpected output") },
            withMcpDomains = { _, _ -> fail("Built-in environment must NEVER query MCP domains") },
        ) { leaf ->
            val remove = assertIs<EnvironmentRemoveCommand>(leaf)
            assertEquals("OldBox", remove.targetName)
            0
        })
        assertNotEquals(0, dispatchCli(
            listOf("environment", "shadow"),
            { _, _ -> },
            withMcpDomains = { _, _ -> fail("Built-in environment domain must NEVER be shadowed by MCP") },
        ) { fail("Unknown environment subcommand must not execute") })
    }

    test("terminal environment-first subcommands parse and validate flags cleanly") {
        val refA = io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")

        assertEquals(0, dispatchCli(
            listOf("terminal", "spawn", "--env", "macbook", "--cwd", "/repo", "--yield-ms", "2500", "--ttl", "120", "--no-tty", "--no-login", "make test"),
            { msg, _ -> fail(msg) },
        ) { leaf ->
            val spawn = assertIs<TerminalSpawnCommand>(leaf)
            assertEquals("macbook", spawn.environmentName)
            assertEquals("/repo", spawn.cwd)
            assertEquals(2500L, spawn.yieldTimeMs)
            assertEquals(120L, spawn.ttlSeconds)
            assertTrue(spawn.noTty)
            assertTrue(spawn.noLogin)
            assertEquals("make test", spawn.command)
            0
        })

        assertEquals(0, dispatchCli(listOf("terminal", "list", "--env", "win11"), { msg, _ -> fail(msg) }) { leaf ->
            assertEquals("win11", assertIs<TerminalListCommand>(leaf).environmentName)
            0
        })

        assertEquals(0, dispatchCli(listOf("terminal", "details", refA.value), { msg, _ -> fail(msg) }) { leaf ->
            assertEquals(refA, assertIs<TerminalDetailsCommand>(leaf).ref)
            0
        })

        assertEquals(0, dispatchCli(listOf("terminal", "read", refA.value, "--follow", "--offset", "16"), { msg, _ -> fail(msg) }) { leaf ->
            val read = assertIs<TerminalReadCommand>(leaf)
            assertEquals(refA, read.ref)
            assertEquals(16uL, read.offset)
            assertTrue(read.follow)
            0
        })

        assertEquals(0, dispatchCli(listOf("terminal", "kill", refA.value), { msg, _ -> fail(msg) }) { leaf ->
            assertEquals(refA, assertIs<TerminalKillCommand>(leaf).ref)
            0
        })
    }

    test("mcp add, remove, login, and logout parse options and positional server name") {
        assertEquals(
            0,
            dispatchCli(
                listOf(
                    "mcp", "add", "notion",
                    "--url", "https://mcp.notion.com/mcp",
                    "--header", "X-Env=prod",
                    "--oauth",
                    "--scope", "read,write",
                    "--description", "Notion workspace",
                    "--disabled",
                ),
                { msg, _ -> fail(msg) },
            ) { leaf ->
                val add = assertIs<McpAddCommand>(leaf)
                assertEquals("notion", add.serverName)
                assertEquals("https://mcp.notion.com/mcp", add.url)
                assertEquals(listOf("X-Env=prod"), add.headers)
                assertTrue(add.oauth)
                assertEquals(listOf("read,write"), add.scopes)
                assertEquals("Notion workspace", add.description)
                assertTrue(add.disabled)
                0
            },
        )

        assertEquals(
            0,
            dispatchCli(
                listOf("mcp", "add", "local-tools", "--env", "thinkpad", "--command", "npx -y @org/mcp"),
                { msg, _ -> fail(msg) },
            ) { leaf ->
                val add = assertIs<McpAddCommand>(leaf)
                assertEquals("local-tools", add.serverName)
                assertEquals("thinkpad", add.envName)
                assertEquals("npx -y @org/mcp", add.command)
                assertFalse(add.disabled)
                0
            },
        )

        assertEquals(0, dispatchCli(listOf("mcp", "remove", "notion"), { msg, _ -> fail(msg) }) { leaf ->
            assertEquals("notion", assertIs<McpRemoveCommand>(leaf).serverName)
            0
        })
        assertEquals(0, dispatchCli(listOf("mcp", "login", "notion"), { msg, _ -> fail(msg) }) { leaf ->
            assertEquals("notion", assertIs<McpLoginCommand>(leaf).serverName)
            0
        })
        assertEquals(0, dispatchCli(listOf("mcp", "logout", "notion"), { msg, _ -> fail(msg) }) { leaf ->
            assertEquals("notion", assertIs<McpLogoutCommand>(leaf).serverName)
            0
        })
    }

    test("session spawn and agent spawn parse --provider, --acp-client, and repeatable --acp-config") {
        assertEquals(0, dispatchCli(
            listOf("session", "spawn", "--cwd", "macbook:/repo", "--provider", " prov-codex-1 "),
            { msg, _ -> fail(msg) },
        ) { leaf ->
            val spawn = assertIs<SessionSpawnCommand>(leaf)
            assertEquals("prov-codex-1", spawn.providerId)
            assertNull(spawn.acpClientConfigId)
            assertTrue(spawn.acpConfigOverrides.isEmpty())
            0
        })

        assertEquals(0, dispatchCli(
            listOf(
                "session", "spawn", "--cwd", "macbook:/repo",
                "--acp-client", " claude-code ",
                "--acp-config", "model=claude-opus=v2",
                "--acp-config", "mode=review",
            ),
            { msg, _ -> fail(msg) },
        ) { leaf ->
            val spawn = assertIs<SessionSpawnCommand>(leaf)
            assertNull(spawn.providerId)
            assertEquals("claude-code", spawn.acpClientConfigId)
            assertEquals(listOf("model" to "claude-opus=v2", "mode" to "review"), spawn.acpConfigOverrides)
            0
        })

        assertEquals(0, dispatchCli(
            listOf("agent", "spawn", "--name", "worker", "--provider", " prov-oauth ", "--message", "check tests"),
            { msg, _ -> fail(msg) },
        ) { leaf ->
            val spawn = assertIs<AgentSpawnCommand>(leaf)
            assertEquals("prov-oauth", spawn.providerId)
            assertNull(spawn.acpClientConfigId)
            0
        })

        assertEquals(0, dispatchCli(
            listOf(
                "agent", "spawn", "--name", "acp-worker",
                "--acp-client", " codex-acp ",
                "--acp-config", "mode=fast",
                "--acp-config", "effort=high",
                "--message", "run review",
            ),
            { msg, _ -> fail(msg) },
        ) { leaf ->
            val spawn = assertIs<AgentSpawnCommand>(leaf)
            assertNull(spawn.providerId)
            assertEquals("codex-acp", spawn.acpClientConfigId)
            assertEquals(listOf("mode" to "fast", "effort" to "high"), spawn.acpConfigOverrides)
            0
        })
    }

    test("runtime failures propagate rather than becoming parser errors") {
        val failure = IllegalStateException("runtime failed")
        assertSame(failure, assertFailsWith<IllegalStateException> {
            dispatchCli(listOf("tui"), { _, _ -> fail("Unexpected parser output") }) { throw failure }
        })
    }

    test("both spawn commands reject every Responses and ACP flag combination before execution") {
        val responses = listOf(
            listOf("--provider", "response-provider"), listOf("--model", "test-model"),
            listOf("--reasoning-effort", "high"), listOf("--service-tier", "priority"),
        )
        val acp = listOf(listOf("--acp-client", "acp-profile"), listOf("--acp-config", "mode=review"))
        val commands = listOf(listOf("session", "spawn"), listOf("agent", "spawn", "--name", "worker", "--message", "run"))
        for (command in commands) {
            for (r in responses) for (a in acp) {
                val diagnostics = mutableListOf<String>()
                val code = dispatchCli(command + r + a, { message, error ->
                    assertTrue(error)
                    diagnostics += message
                }) { fail("Mixed flags must not enter execution") }
                assertNotEquals(0, code)
                assertContains(diagnostics.single(), "cannot be used with ACP options")
            }
        }
        assertFailsWith<UsageError> {
            CommandLineParser.parseAndRun(
                AgentSpawnCommand(),
                listOf("--name", "worker", "--message", "run", "--model", "test-model", "--acp-config", "mode=review"),
            ) { assertIs<AgentSpawnCommand>(it).validate() }
        }
    }

    test("agent spawn parses service tier and optional request user input mode") {
        for ((mode, value) in listOf(
            null to null, "ask_user" to RequestUserInputMode.AskUser, "no_question" to RequestUserInputMode.NoQuestion,
        )) {
            val args = listOf("agent", "spawn", "--name", "worker", "--message", "task", "--service-tier", "priority") +
                if (mode == null) emptyList() else listOf("--request-user-input-mode", mode)
            assertEquals(0, dispatchCli(args, { msg, _ -> fail(msg) }) { leaf ->
                val command = assertIs<AgentSpawnCommand>(leaf)
                assertEquals(ServiceTier.Fast, command.serviceTier)
                assertEquals(value, command.requestUserInputMode)
                0
            })
        }
    }
}
