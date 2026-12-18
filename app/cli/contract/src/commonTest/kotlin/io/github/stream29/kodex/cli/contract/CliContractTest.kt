package io.github.stream29.kodex.cli.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliContractTest {
    @Test
    fun allStaticDomainsAndLeavesHaveOfflineHelp() {
        assertEquals(CliCommandId.entries.toSet(), CliContract.staticCommands.map { it.id }.toSet())
        for (path in CliContract.reservedTopLevelNames.map { listOf(it) } + CliCommandId.entries.map { it.path }) {
            val help = assertIs<CliParseResult.Help>(CliContract.parse(path + "--help"))
            assertFalse(help.isRoot)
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
    fun createScheduleRequiresDescriptionMessageAndOneZonedOrOneShotTrigger() {
        val trigger = "--delay-seconds=60"
        val description = "--description=Morning check"
        val message = "--message=Read mail"
        usage("schedule", "create", message, trigger)
        usage("schedule", "create", description, trigger)
        usage("schedule", "create", description, message, "--stdin", trigger)
        usage("schedule", "create", "--description= ", message, trigger)
        usage("schedule", "create", description, "--message= ", trigger)
        usage("schedule", "create", description, message)
        usage("schedule", "create", description, message, trigger, "--at=2030-01-01T00:00:00Z")
        usage("schedule", "create", description, message, trigger, "--session=1")
        val bare = usage("schedule", "create", description, "--stdin", "--cron=0 9 * * 1-5")
        assertTrue("CRON_TZ=Asia/Shanghai" in bare.text, bare.text)
        val fromStdin = parsed("schedule", "create", "--agent=7", description, "--stdin", "--cron=CRON_TZ=Asia/Shanghai 0 9 * * 1-5")
        assertEquals(StdinSpec(MaxCliStdinBytes, false), fromStdin.stdinSpec)
        assertEquals("7", fromStdin.arguments.option("--agent"))
        assertNull(parsed("schedule", "create", description, message, trigger).stdinSpec)
        parsed("schedule", "list")
        parsed("schedule", "list", "--all")
        usage("schedule", "list", "--all", "--agent=7")
    }

    @Test
    fun updateScheduleAcceptsIndividualChangesAndRejectsEmptyOrConflictingFields() {
        fun invalid(vararg changes: String) = usage("schedule", "update", "42", *changes)
        fun edit(vararg changes: String) = parsed("schedule", "update", "42", *changes)
        invalid()
        for (value in listOf("1", "yes", "False", "TRUE", " true ")) invalid("--enabled=$value")
        invalid("--description= ")
        invalid("--message=\t")
        invalid("--message=read", "--stdin")
        invalid("--cron=0 1 * * 1-5")
        invalid("--cron=CRON_TZ=UTC 99 1 * * 1-5")
        invalid("--cron=CRON_TZ=UTC 0 1 * * 1-5", "--delay-seconds=10")
        for (value in listOf("true", "false")) assertEquals(value, edit("--enabled=$value").arguments.option("--enabled"))
        assertEquals(StdinSpec(MaxCliStdinBytes, false), edit("--stdin").stdinSpec)
        assertNull(edit("--message=read").stdinSpec)
        edit("--description=Morning")
        edit("--cron=CRON_TZ=UTC 0 1 * * 1-5")
        edit("--at=2030-01-01T00:00:00Z", "--message=Go", "--enabled=true")
    }

    @Test
    fun shellCommandsAcceptOnlyDerivedRegistrationsAndPartialUpdates() {
        parsed("shell", "list", "--env", "local")
        parsed("shell", "refresh")
        parsed("shell", "remove", "sql")
        parsed("shell", "add", "sql", "--base=sh", "--script=exec sqlite3 \"\$KODEX_CMD\"")
        parsed("shell", "update", "sql", "--base=sh")
        parsed("shell", "update", "sql", "--script=echo")
        parsed("shell", "update", "sql", "--description=query")
        assertEquals(StdinSpec(MaxCliStdinBytes, false), parsed("shell", "update", "sql", "--stdin").stdinSpec)
        usage("shell", "set-default", "bash")
        usage("shell", "add", "sql", "--stdin")
        usage("shell", "add", "sql", "--base=sh")
        usage("shell", "update", "sql", "--env=local")
        for (action in listOf("add", "update")) {
            usage("shell", action, "sql", "--base=sh", "--script=echo", "--stdin")
            for (removed in listOf("--kind=sh", "--executable=/bin/sh", "--arg=x", "--env-var=a=b", "--login", "--no-login")) {
                usage("shell", action, "sql", "--base=sh", "--script=echo", removed)
            }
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
        assertEquals(StdinSpec(MaxCliStdinBytes, false), parsed("agent", "spawn", "--stdin").stdinSpec)
        usage("agent", "status", "--stdin")
        usage("config", "login", "--stdin")
        usage("config", "login", "--password-stdin")
        usage("daemon", "register", "--password-stdin")
        usage("provider", "add-codex-api", "--api-key-stdin")
        val deepSeek = listOf("provider", "add-deepseek-responses")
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
    fun spawnDefersCallerRequirementsAndPreservesRootOptions() {
        parsed("agent", "spawn")
        parsed("agent", "spawn", "--name=child", "--message=task", "--cwd=env:/work", "--provider=p",
            "--model=m", "--reasoning-effort=high", "--service-tier=default")
        val call = parsed("agent", "spawn", "--root", "--name=Title", "--stdin", "--acp-client=profile",
            "--acp-config=model=a", "--acp-config=effort=b")
        assertTrue(call.arguments.flag("--root"))
        assertEquals(call.remoteArgs, parsed(*call.remoteArgs.toTypedArray()).remoteArgs)
        parsed("session", "spawn", "--name=Title")
        usage("session", "spawn", "--root")
        for (domain in listOf("agent", "session")) {
            usage(domain, "spawn", "--message=task", "--stdin")
            usage(domain, "spawn", "--model=x", "--acp-client=y")
            usage(domain, "spawn", "--acp-config=bad")
            usage(domain, "spawn", "--name= ")
            usage(domain, "spawn", "--name=a\nb")
        }
    }

    @Test
    fun agentListAndReadValidateFiltersAndBounds() {
        assertNull(parsed("agent", "list").arguments.typeFilter())
        val list = parsed("agent", "list", "--parent=0", "--offset=0", "--limit=200",
            "--types=Root.Active,Subagent", "--types=Root.Scheduled,Root.Archived")
        assertEquals(setOf("Root.Active", "Subagent", "Root.Scheduled", "Root.Archived"),
            parsed(*list.remoteArgs.toTypedArray()).arguments.typeFilter())
        for (bad in listOf("--types=Root", "--types=Subagent,", "--types=message_commit", "--parent=-1",
            "--offset=-1", "--offset=2147483648", "--limit=0", "--limit=201", "--limit=abc")) {
            usage("agent", "list", bad)
        }
        parsed("agent", "read", "--agent=1")
        val read = parsed("agent", "read", "-a0", "--from=0", "--to=0", "--first=1",
            "--types=user_message,message_commit", "--types=settings_snapshot", "--expected-epoch=${Long.MAX_VALUE}")
        assertEquals(setOf("user_message", "message_commit", "settings_snapshot"), read.arguments.typeFilter())
        parsed("agent", "read", "--agent=1", "--last=200", "--expected-epoch=0")
        usage("agent", "read")
        usage("agent", "read", "--agent=1", "--first=1", "--last=1")
        usage("agent", "read", "--agent=1", "--from=3", "--to=2")
        for (bad in listOf("--from=-1", "--to=-1", "--first=0", "--last=201", "--expected-epoch=-1",
            "--expected-epoch=9223372036854775808", "--types=Subagent", "--types=UserMessage", "--types=,user_message")) {
            usage("agent", "read", "--agent=1", bad)
        }
    }

    @Test
    fun renameRequiresAgentAndSingleLineName() {
        parsed("agent", "rename", "--agent=0", "--name= 项目 ")
        usage("agent", "rename", "--name=x")
        usage("agent", "rename", "--agent=1")
        usage("agent", "rename", "--agent=-1", "--name=x")
        for (name in listOf("", "  ", "\tx", "x\ny", "x\u007f")) usage("agent", "rename", "--agent=1", "--name=$name")
        usage("session", "rename", "--session=1", "--name=x")
    }

    private fun parsed(vararg args: String): CliParseResult.ParsedCommand =
        assertIs<CliParseResult.ParsedCommand>(CliContract.parse(args.toList()))

    private fun usage(vararg args: String): CliParseResult.UsageError =
        assertIs<CliParseResult.UsageError>(CliContract.parse(args.toList())).also { assertEquals(2, it.exitCode) }
}
