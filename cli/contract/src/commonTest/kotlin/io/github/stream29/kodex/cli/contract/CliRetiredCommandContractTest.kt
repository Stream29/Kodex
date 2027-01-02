package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliRetiredCommandContractTest {
    @Test
    fun tuiIsRetiredNotDynamicCandidateAndReturnsExitCode2WithWebGuidance() {
        assertFalse(CliContract.isDynamicCandidate("tui"))
        assertTrue("tui" in CliContract.reservedTopLevelNames)
        assertEquals(
            listOf(DynamicMcpCommand("linear", "Issue tracker")),
            CliContract.projectDynamicCommands(
                listOf(
                    DynamicMcpCommand("tui", "Should be rejected"),
                    DynamicMcpCommand("provider", "Should be rejected"),
                    DynamicMcpCommand("linear", "Issue tracker"),
                ),
            ),
        )

        for (argv in listOf(listOf("tui"), listOf("tui", "--foo"), listOf("tui", "--help"), listOf("tui", "open"))) {
            val parsed = assertIs<CliParseResult.UsageError>(
                CliContract.parse(argv, dynamicCommands = null),
                "Expected retired UsageError for $argv",
            )
            assertEquals(2, parsed.exitCode, "Expected exit code 2 for $argv")
            assertNull(parsed.namespace, "Retired command $argv must not bind an active namespace")
            assertTrue("tui" in parsed.text.lowercase() && "web" in parsed.text.lowercase(), parsed.text)
        }

        val rootHelp = CliContract.renderRootHelp(dynamicCommands = null)
        assertFalse("kodex tui" in rootHelp, rootHelp)
    }

    @Test
    fun providerRetirementAndOrdinaryCliCommandsRemainIntact() {
        assertFalse(CliContract.isDynamicCandidate("provider"))
        val retiredProvider = assertIs<CliParseResult.UsageError>(CliContract.parse(listOf("provider", "list")))
        assertEquals(2, retiredProvider.exitCode)
        assertTrue("kodex llm" in retiredProvider.text, retiredProvider.text)

        val llmList = assertIs<CliParseResult.ParsedCommand>(CliContract.parse(listOf("llm", "list")))
        assertEquals(CliCommand.Static(CliCommandId.ProviderList), llmList.command)

        val frontendHook = assertIs<CliParseResult.ParsedCommand>(
            CliContract.parse(
                listOf("hook", "add", "--name", "web-err", "--env", "dev", "--command", "echo ok", "--scope", "frontend"),
            ),
        )
        assertEquals(CliCommand.Static(CliCommandId.HookAdd), frontendHook.command)
        assertEquals(ParsedStaticArgs.HookWrite(CliHookSection.Frontend), frontendHook.arguments.parsed)

        val launcherErr = assertIs<CliParseResult.UsageError>(CliContract.parse(listOf("launcher", "status")))
        assertEquals(CliNamespace.Launcher, launcherErr.namespace)
        assertEquals(2, launcherErr.exitCode)
        for (localTop in listOf("config", "daemon")) {
            val localErr = assertIs<CliParseResult.UsageError>(CliContract.parse(listOf(localTop, "status")))
            assertEquals(CliNamespace.Local, localErr.namespace)
            assertEquals(2, localErr.exitCode)
        }
    }
}
