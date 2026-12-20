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
    fun rejectsTransportOptionsWithoutEchoingValues() {
        assertFalse("secret" in usage("agent", "status", "--token", "secret").text)
        assertEquals("--token", parsed("agent", "commit", "-m", "--token").arguments.option("--message"))
    }

    @Test
    fun positionalsAndGluedShortOptionsRoundTripWithoutReinterpretingTheirValues() {
        val read = parsed("terminal", "read", "--", "-ref")
        assertEquals(listOf("-ref"), read.arguments.positionals)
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
        usage("image", "-pPrompt", "--frame-count", "4")
        usage("image", "-pOne", "--prompt", "Two")
    }

    @Test
    fun helpDistinguishesTimedWaitsFromUserRequestedSchedules() {
        fun help(vararg path: String): String =
            assertIs<CliParseResult.Help>(CliContract.parse(path.toList() + "--help")).text
                .replace(Regex("\\s+"), " ")

        val event = help("event")
        assertTrue("question resolutions or a timeout" in event)
        assertFalse("schedule triggers" in event)
        val await = help("event", "await")
        assertTrue("Managed ACP always requires --timeout." in await)
        assertTrue("Pass --event for known targets" in await)
        assertTrue("Omit --event only for a pure timed delay/recheck" in await)
        assertTrue("Retired is returned only for external CLI waits" in await)
        assertTrue("do not create a kodex schedule for waiting or delayed follow-up checks" in await)
        val create = help("schedule", "create")
        assertTrue("Use only when the user wants a persisted scheduled task or timed reminder" in create)
        assertTrue("Do not use schedules for in-turn waiting, retry backoff, or delayed follow-up checks" in create)
        assertTrue("use the built-in await_event tool or kodex event await --timeout instead" in create)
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
        usage("schedule", "create", description, message, "--file=input", trigger)
        usage("schedule", "create", "--description= ", message, trigger)
        usage("schedule", "create", description, "--message= ", trigger)
        usage("schedule", "create", description, message)
        usage("schedule", "create", description, message, trigger, "--at=2030-01-01T00:00:00Z")
        usage("schedule", "create", description, message, trigger, "--session=1")
        val bare = usage("schedule", "create", description, "--file=input", "--cron=0 9 * * 1-5")
        assertTrue("CRON_TZ=Asia/Shanghai" in bare.text, bare.text)
        val fromFile = parsed("schedule", "create", "--agent=7", description, "--file=input", "--cron=CRON_TZ=Asia/Shanghai 0 9 * * 1-5")
        assertEquals("7", fromFile.arguments.option("--agent"))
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
        invalid("--message=read", "--file=input")
        invalid("--cron=0 1 * * 1-5")
        invalid("--cron=CRON_TZ=UTC 99 1 * * 1-5")
        invalid("--cron=CRON_TZ=UTC 0 1 * * 1-5", "--delay-seconds=10")
        for (value in listOf("true", "false")) assertEquals(value, edit("--enabled=$value").arguments.option("--enabled"))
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
        usage("shell", "set-default", "bash")
        usage("shell", "add", "sql", "--file=input")
        usage("shell", "add", "sql", "--base=sh")
        usage("shell", "update", "sql", "--env=local")
        for (action in listOf("add", "update")) {
            usage("shell", action, "sql", "--base=sh", "--script=echo", "--file=input")
            for (removed in listOf("--kind=sh", "--executable=/bin/sh", "--arg=x", "--env-var=a=b", "--login", "--no-login")) {
                usage("shell", action, "sql", "--base=sh", "--script=echo", removed)
            }
        }
    }

    @Test
    fun fileCommandsAndSqlAlternatives() {
        val accepting = remoteCliLeaves.filter { leaf -> leaf.options.any { it.name == "--file" && !it.hidden } }
        assertEquals(20, accepting.size)
        parsed("agent", "sql", "--schema")
        parsed("agent", "sql", "--query=select 1")
        parsed("agent", "sql", "--file=env:q.sql")
        usage("agent", "sql", "--file=q", "--schema")
        usage("agent", "sql", "--query=select 1", "--file=q")
        usage("event", "await", "--file=never-read")
        usage("agent", "status", "--file=x")
        parsed("docs", "lookup", "--file=env:args")
        parsed("terminal", "write", "ref", "--file=empty", "--eof")
        usage("terminal", "write", "ref", "chars", "--file=x")
        usage("terminal", "spawn", "--file=x", "--timeout", "-1")
        usage("ask", "answer", "not-an-id", "--file=x")
        usage("agent", "commit", "--agent", "not-an-id", "-m", "note", "--file=x")
    }

    @Test
    fun commitRequiresMessageAndUsesFileOnlyForTodo() {
        val literal = parsed("agent", "commit", "-m", "--file").arguments
        assertEquals("--file", literal.option("--message"))
        assertEquals(null, literal.option("--file"))
        assertEquals("[]", parsed("agent", "commit", "-m", "done", "--todo", "[]").arguments.option("--todo"))
        assertEquals("todo", parsed("agent", "commit", "--message=note", "--file=todo").arguments.option("--file"))
        usage("agent", "commit", "--file=x")
        usage("agent", "commit", "--todo=[]")
        usage("agent", "commit", "-m", "note", "--todo=[]", "--file=x")
    }

    @Test
    fun dynamicMcpDistinguishesDiscoveryToolInvocationHelpAndSyntaxError() {
        assertEquals(CliCommand.DynamicMcp("docs", null), parsed("docs").command)
        val servers = listOf(DynamicMcpCommand("docs", "Search docs"))
        val help = assertIs<CliParseResult.Help>(CliContract.parse(listOf("docs", "--help"), servers))
        assertEquals(CliCommand.DynamicMcp("docs", null), help.dynamicTarget)
        val toolHelp = assertIs<CliParseResult.Help>(
            CliContract.parse(listOf("docs", "lookup", "--help"), servers),
        )
        assertEquals(CliCommand.DynamicMcp("docs", "lookup"), toolHelp.dynamicTarget)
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
        usage("docs", "lookup", "--json", "{}", "--file=input")
        usage("docs", "--file=input")
        assertIs<CliParseResult.UsageError>(CliContract.parse(listOf("unknown", "tool"), servers))
        assertEquals(CliNamespace.RemoteStatic, usage("agent", "unknown").namespace)
    }

    @Test
    fun spawnDefersCallerRequirementsAndPreservesRootOptions() {
        parsed("agent", "spawn")
        parsed("agent", "spawn", "--name=child", "--message=task", "--cwd=env:/work", "--provider=p",
            "--model=m", "--reasoning-effort=high", "--service-tier=default")
        val call = parsed("agent", "spawn", "--root", "--name=Title", "--file=input", "--acp-client=profile",
            "--acp-config=model=a", "--acp-config=effort=b")
        assertTrue(call.arguments.flag("--root"))
        parsed("session", "spawn", "--name=Title")
        usage("session", "spawn", "--root")
        for (domain in listOf("agent", "session")) {
            usage(domain, "spawn", "--message=task", "--file=input")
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
            list.arguments.typeFilter())
        for (bad in listOf("--types=Root", "--types=Subagent,", "--types=message_commit", "--parent=-1",
            "--offset=-1", "--offset=2147483648", "--limit=0", "--limit=201", "--limit=abc")) {
            usage("agent", "list", bad)
        }
        parsed("agent", "read", "--agent=1")
        val read = parsed("agent", "read", "-a0", "--from=2147483648", "--to=${Long.MAX_VALUE}", "--first=1",
            "--types=IndexEvent.Steer,IndexEvent.NoSteer", "--types=Snapshot.LlmSettings", "--expected-epoch=${Long.MAX_VALUE}")
        assertEquals(setOf("IndexEvent.Steer", "IndexEvent.NoSteer", "Snapshot.LlmSettings"), read.arguments.typeFilter())
        usage("agent", "read", "--agent=1", "--from=0")
        parsed("agent", "revert", "--agent=1", "--until-exclusive=2147483648", "--expected-epoch=0", "--resume=false")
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

    @Test
    fun agentConfigSetHelpDocumentsPreemptionAndResumeSemantics() {
        val help = assertIs<CliParseResult.Help>(CliContract.parse(listOf("agent", "config", "set", "--help")))
        val normalized = help.text.replace(Regex("\\s+"), " ")
        assertTrue("false stops the turn immediately" in normalized)
        assertTrue("preempts the current turn at the next safepoint" in normalized)
        assertTrue("Use --resume true if the Agent must continue working or send a reply" in normalized)
        assertTrue("use --resume false only to stop immediately after applying the change" in normalized)
        assertTrue("Switch early before long work when changing --cwd." in normalized)
    }

    private fun parsed(vararg args: String): CliParseResult.ParsedCommand =
        assertIs<CliParseResult.ParsedCommand>(CliContract.parse(args.toList()))

    private fun usage(vararg args: String): CliParseResult.UsageError =
        assertIs<CliParseResult.UsageError>(CliContract.parse(args.toList())).also { assertEquals(2, it.exitCode) }
}
