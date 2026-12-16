package io.github.stream29.kodex.cli.contract

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliContractTest {
    @Test
    fun rootHelpUsesOneProjectionAndListsDynamicServersSeparately() {
        val offline = assertIs<CliParseResult.Help>(CliContract.parse(emptyList()))
        assertTrue(offline.isRoot)
        assertEquals(offline, CliContract.parse(listOf("--help")))
        assertEquals(offline, CliContract.parse(listOf("-h")))
        assertContains(offline.text, "MCP Servers:")
        assertContains(offline.text, "offline")
        val discovered = listOf(DynamicMcpCommand("docs", "Search the docs"), DynamicMcpCommand("agent", "Collision"))
        val online = CliContract.renderRootHelp(discovered)
        assertEquals(online, assertIs<CliParseResult.Help>(CliContract.parse(listOf("--help"), discovered)).text)
        assertContains(online, "Search the docs")
        assertFalse("Collision" in online)
        assertContains(CliContract.renderRootHelp(emptyList()), "No servers available")
    }

    @Test
    fun allStaticDomainsAndLeavesHaveOfflineHelp() {
        val local = setOf("tui", "config", "daemon")
        val remote = setOf(
            "acp", "agent", "ask", "environment", "event", "hook", "image", "mcp",
            "provider", "schedule", "search", "session", "settings", "shell", "terminal", "tool",
        )
        assertEquals(local + remote + "launcher", CliContract.reservedTopLevelNames)
        assertEquals(CliCommandId.entries.toSet(), CliContract.staticCommands.map { it.id }.toSet())
        for (path in CliContract.reservedTopLevelNames.map { listOf(it) } + CliCommandId.entries.map { it.path }) {
            val help = assertIs<CliParseResult.Help>(CliContract.parse(path + "--help"))
            assertFalse(help.isRoot)
            assertContains(help.text, "kodex ${path.joinToString(" ")}")
            for (retired in listOf("--resume-attempt", "--password-stdin", "--api-key-stdin", "--script-stdin")) {
                assertFalse(retired in help.text, help.text)
            }
        }
        for (group in listOf("config", "daemon", "agent")) {
            assertFalse(assertIs<CliParseResult.Help>(CliContract.parse(listOf(group))).isRoot)
        }
    }

    @Test
    fun transportOptionsMergeAcrossRootGroupAndLeaf() {
        val tui = parsed("--backend-url", "https://local.example", "tui", "--token=token")
        assertEquals(CliCommand.Static(CliCommandId.Tui), tui.command)
        assertEquals("https://local.example", tui.backend?.backendUrl)
        assertEquals("token", tui.backend?.token)
        assertEquals(emptyList(), tui.remoteArgs)
        val remote = parsed("--token", "rootToken", "agent", "--backend-url=https://backend.example",
            "commit", "-m", "--token", "--token", "tailToken")
        assertEquals("https://backend.example", remote.backend?.backendUrl)
        assertEquals("tailToken", remote.backend?.token)
        assertEquals("--token", remote.arguments.option("--message"))
        assertEquals(listOf("agent", "commit", "--message=--token"), remote.remoteArgs)
        assertNull(parsed(*remote.remoteArgs.toTypedArray()).backend)
        val help = assertIs<CliParseResult.Help>(CliContract.parse(listOf("--backend-url", "https://backend.example", "--help")))
        assertEquals("https://backend.example", help.backend?.backendUrl)
        val stale = usage("agent", "status", "--new-option", "--token=tailToken")
        assertEquals(CliNamespace.RemoteStatic, stale.namespace)
        assertEquals("tailToken", stale.backend?.token)
        assertEquals(CliNamespace.Local, usage("--backend-url", "https://backend.example", "config", "typo").namespace)
    }

    @Test
    fun positionalsAndGluedShortOptionsRoundTripWithoutReinterpretingTheirValues() {
        val read = parsed("terminal", "read", "--", "-ref")
        assertEquals(listOf("-ref"), read.arguments.positionals)
        assertEquals(read.remoteArgs, parsed(*read.remoteArgs.toTypedArray()).remoteArgs)
        val image = parsed(
            "image", "-pMake an image", "-i/ref/a.png", "-iother:/b.png", "-ephoto", "-a42",
            "--gif", "--frame-count=4", "--frame-duration-ms=400",
        )
        assertEquals(CliCommand.Static(CliCommandId.Image), image.command)
        assertEquals(listOf("/ref/a.png", "other:/b.png"), image.arguments.values("--image"))
        assertEquals("Make an image", image.arguments.option("--prompt"))
        assertEquals("photo", image.arguments.option("--env"))
        assertEquals("42", image.arguments.option("--agent"))
        assertTrue(image.arguments.flag("--gif"))
        assertNull(image.stdinSpec)
        assertEquals(image.remoteArgs, parsed(*image.remoteArgs.toTypedArray()).remoteArgs)
        usage("image", "-pPrompt", "--frame-count", "4")
        usage("image", "-pOne", "--prompt", "Two")
    }

    @Test
    fun eventAwaitPreservesTargetsAndDefersCallerPolicyToBackend() {
        val targets = listOf("agent:1:stopped:2", "agent:3:stopped:4")
        val call = parsed("event", "await", "--event", targets[0], "--event=${targets[1]}",
            "--timeout", "60", "--message", "wait for a turn")
        assertEquals(CliCommand.Static(CliCommandId.EventAwait), call.command)
        assertEquals(targets, call.arguments.values("--event"))
        assertEquals("60", call.arguments.option("--timeout"))
        assertEquals("wait for a turn", call.arguments.option("--message"))
        assertEquals(call.remoteArgs, parsed(*call.remoteArgs.toTypedArray()).remoteArgs)
        assertNull(call.stdinSpec)
        parsed("event", "await", "--timeout", "1")
        parsed("event", "await", "--event", targets[0])
        for (timeout in listOf("0", "-1", "+1", "01", "0.5", "60s", Long.MAX_VALUE.toString(), "9223372036854775808")) {
            usage("event", "await", "--timeout=$timeout")
        }
        for (message in listOf(" ", "a\nb", "a\rb")) usage("event", "await", "--message=$message")
        usage("event", "await", "--timeout", "1", "--timeout", "2")
    }

    @Test
    fun eventAwaitHelpAndLegacyMigration() {
        val help = assertIs<CliParseResult.Help>(CliContract.parse(listOf("event", "await", "--help"))).text
        for (part in listOf("--event", "--timeout", "--message", "ANY", "ACP", "retired", "unknown",
            "completion_event_id", "exited_event_id", "resolved_event_id", "next_fire_event_id", "current_stop_event_id")) {
            assertContains(help, part)
        }
        for (option in listOf("--stdin", "--json")) assertFalse(option in help)
        for (option in listOf("--stdin", "--json={}")) {
            val error = usage("event", "await", option).text
            for (part in listOf("terminal:<ref>:exited", "agent:<id>:stopped:<turn>", "expected_cache_nonce",
                "agent_stopped", "milliseconds", "seconds")) assertContains(error, part)
        }
    }

    @Test
    fun stdinIsExposedOnlyForSyntacticallyValidRequestsThatSelectIt() {
        val ordinary = listOf(
            listOf("shell", "add", "my-shell", "--base", "sh", "--stdin"),
            listOf("shell", "update", "my-shell", "--base", "sh", "--stdin"),
            listOf("terminal", "write", "ref", "--stdin", "--eof"),
            listOf("terminal", "spawn", "--stdin"),
            listOf("ask", "create", "--stdin", "--wait"),
            listOf("acme", "lookup", "--stdin", "-e", "env"),
        )
        ordinary.forEach { assertEquals(StdinSpec(MaxCliStdinBytes, false), parsed(*it.toTypedArray()).stdinSpec, it.toString()) }
        val secret = listOf(
            listOf("provider", "add-codex-api", "--label", "test", "--base-url", "https://api.example", "--stdin"),
            listOf("provider", "add-deepseek-responses", "--label", "test", "--stdin"),
            listOf("provider", "update", "provider", "--stdin"),
            listOf("config", "login", "--username", "admin", "--stdin"),
            listOf("daemon", "register", "--username", "admin", "--stdin"),
        )
        secret.forEach { assertTrue(parsed(*it.toTypedArray()).stdinSpec?.secret == true, it.toString()) }
        assertEquals(StdinSpec(64 * 1024, false), parsed("agent", "sql", "--stdin").stdinSpec)
        assertEquals(StdinSpec(64 * 1024, true), parsed("config", "login", "--username", "admin", "--stdin").stdinSpec)
        assertNull(parsed("agent", "status", "--agent", "1").stdinSpec)
        assertNull(parsed("agent", "commit", "-m", "--stdin").stdinSpec)
        assertNull(parsed("terminal", "write", "ref", "--", "--stdin").stdinSpec)
        assertNull(parsed("agent", "sql", "--schema").stdinSpec)
        assertIs<CliParseResult.Help>(CliContract.parse(listOf("agent", "sql", "--stdin", "--help")))
        usage("agent", "sql", "--stdin", "--schema")
        usage("agent", "spawn", "--stdin")
        usage("agent", "status", "--stdin")
        usage("config", "login", "--stdin")
        usage("config", "login", "--password-stdin")
        usage("daemon", "register", "--password-stdin")
        usage("provider", "add-codex-api", "--api-key-stdin")
        val deepSeek = listOf("provider", "add-deepseek-responses")
        val help = assertIs<CliParseResult.Help>(CliContract.parse(deepSeek + "--help"))
        assertFalse("--image-model" in help.text)
        assertFalse("remote_v2" in help.text)
        usage(*deepSeek.toTypedArray(), "--label", "test", "--stdin", "--image-model", "image")
        usage(*deepSeek.toTypedArray(), "--label", "test", "--stdin", "--base-url", " ")
        usage(*deepSeek.toTypedArray(), "--label", "test")
        usage("shell", "add", "sh", "--base", "bash", "--script-stdin")
        usage("terminal", "write", "--stdin")
        usage("terminal", "write", "ref", "chars", "--stdin")
        usage("terminal", "spawn", "--stdin", "--timeout", "-1")
        usage("ask", "answer", "not-an-id", "--stdin")
        usage("agent", "commit", "--agent", "not-an-id", "--stdin")
        usage("mcp", "login", "acme", "--resume-attempt", "ref")
    }

    @Test
    fun dynamicMcpDistinguishesDiscoveryToolInvocationHelpAndSyntaxError() {
        assertEquals(CliCommand.DynamicMcp("docs", null), parsed("docs").command)
        val servers = listOf(DynamicMcpCommand("docs", "Search docs"))
        val help = assertIs<CliParseResult.Help>(CliContract.parse(listOf("docs", "--help"), servers))
        assertEquals(CliCommand.DynamicMcp("docs", null), help.dynamicTarget)
        assertContains(help.text, "--env")
        assertContains(help.text, "--json")
        assertContains(help.text, "--stdin")
        val toolHelp = assertIs<CliParseResult.Help>(
            CliContract.parse(listOf("--backend-url", "https://backend.example", "docs", "lookup", "--help"), servers),
        )
        assertEquals(CliCommand.DynamicMcp("docs", "lookup"), toolHelp.dynamicTarget)
        assertEquals("https://backend.example", toolHelp.backend?.backendUrl)
        val dashedToolHelp = assertIs<CliParseResult.Help>(
            CliContract.parse(listOf("docs", "--help", "--", "-tool"), servers),
        )
        assertEquals(CliCommand.DynamicMcp("docs", "-tool"), dashedToolHelp.dynamicTarget)
        assertNull(assertIs<CliParseResult.Help>(CliContract.parse(listOf("agent", "--help"), servers)).dynamicTarget)
        val serverHelpText = CliContract.renderDynamicMcpServerHelp(
            server = "docs",
            summary = "Docs server instructions",
            tools = listOf(DynamicMcpTool("lookup", "Look up an article")),
        )
        assertContains(serverHelpText, "kodex docs")
        assertContains(serverHelpText, "lookup")
        assertContains(serverHelpText, "Look up an article")
        val toolHelpText = CliContract.renderDynamicMcpToolHelp(
            server = "docs",
            tool = DynamicMcpTool("lookup", "Look up an article", """{"type":"object"}"""),
        )
        assertContains(toolHelpText, "kodex docs lookup")
        assertContains(toolHelpText, "--json")
        assertContains(toolHelpText, "--stdin")
        assertContains(toolHelpText, "--env")
        assertContains(toolHelpText, "Input JSON Schema:")
        assertContains(toolHelpText, """{"type":"object"}""")
        val call = assertIs<CliParseResult.ParsedCommand>(
            CliContract.parse(listOf("docs", "lookup", "--json", "{}", "-ephoto"), servers),
        )
        assertEquals(CliCommand.DynamicMcp("docs", "lookup"), call.command)
        assertEquals("photo", call.arguments.option("--env"))
        assertEquals("{}", call.arguments.option("--json"))
        assertEquals(call.remoteArgs, parsed(*call.remoteArgs.toTypedArray()).remoteArgs)
        usage("docs", "lookup", "--json", "{}", "--stdin")
        usage("docs", "--stdin")
        assertIs<CliParseResult.UsageError>(CliContract.parse(listOf("unknown", "tool"), servers))
        assertEquals(CliNamespace.RemoteStatic, usage("agent", "unknown").namespace)
    }

    @Test
    fun sessionArchiveAndUnarchiveRequireAgentAndRejectLegacySession() {
        val archive = parsed("session", "archive", "--agent", "7")
        assertEquals(CliCommand.Static(CliCommandId.SessionArchive), archive.command)
        assertEquals("7", archive.arguments.option("--agent"))
        assertNull(archive.stdinSpec)
        assertEquals(listOf("session", "archive", "--agent=7"), archive.remoteArgs)
        assertEquals(archive.remoteArgs, parsed(*archive.remoteArgs.toTypedArray()).remoteArgs)

        val unarchive = parsed("session", "unarchive", "-a", "7")
        assertEquals(CliCommand.Static(CliCommandId.SessionUnarchive), unarchive.command)
        assertEquals("7", unarchive.arguments.option("--agent"))
        assertNull(unarchive.stdinSpec)
        assertEquals(listOf("session", "unarchive", "--agent=7"), unarchive.remoteArgs)
        assertEquals(unarchive.remoteArgs, parsed(*unarchive.remoteArgs.toTypedArray()).remoteArgs)

        usage("session", "archive")
        usage("session", "unarchive")
        usage("session", "archive", "--session", "7")
        usage("session", "unarchive", "--session", "7")
        usage("session", "archive", "--agent", "-1")
        usage("session", "unarchive", "--agent", "not-an-id")

        val completeHelp = assertIs<CliParseResult.Help>(CliContract.parse(listOf("agent", "complete", "--help")))
        assertContains(completeHelp.text, "subagent")
        assertContains(completeHelp.text, "kodex session archive")
        val reopenHelp = assertIs<CliParseResult.Help>(CliContract.parse(listOf("agent", "reopen", "--help")))
        assertContains(reopenHelp.text, "subagent")
        assertContains(reopenHelp.text, "kodex session unarchive")
    }

    private fun parsed(vararg args: String): CliParseResult.ParsedCommand =
        assertIs<CliParseResult.ParsedCommand>(CliContract.parse(args.toList()))

    private fun usage(vararg args: String): CliParseResult.UsageError =
        assertIs<CliParseResult.UsageError>(CliContract.parse(args.toList())).also { assertEquals(2, it.exitCode) }
}
