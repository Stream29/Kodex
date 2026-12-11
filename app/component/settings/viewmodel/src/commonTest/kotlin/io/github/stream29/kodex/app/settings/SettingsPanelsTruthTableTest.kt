@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentcontext.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.accountusage.AccountUsageState
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesDependencies
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesState
import io.github.stream29.kodex.app.applicationpreferences.createApplicationPreferencesViewModel
import io.github.stream29.kodex.app.authenticationsettings.*
import io.github.stream29.kodex.app.contextsourcesettings.*
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.usagereset.contract.UsageResetDependencies
import io.github.stream29.kodex.app.usagereset.createUsageResetViewModel
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.accountusage.CodexAccountTokenUsage
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSnapshot
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredit
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredits
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.*
import kotlin.time.Instant

val settingsPanelsPureTruthTableTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("MCP status projection exhaustive truth table across enabled x authentication x connection") {
        val authStates = listOf(
            McpAuthenticationState.NotConfigured,
            McpAuthenticationState.LoginRequired,
            McpAuthenticationState.ReauthorizationRequired,
            McpAuthenticationState.Authorizing,
            McpAuthenticationState.Authorized,
            McpAuthenticationState.Refreshing,
            McpAuthenticationState.Failed("token rejected"),
        )
        val connections: List<McpClientState?> = listOf(
            null,
            McpClientState.AuthenticationBlocked,
            McpClientState.Initializing,
            McpClientState.Connecting,
            McpClientState.Healthy,
            McpClientState.Closed,
        ) + McpClientFailureReason.entries.map { McpClientState.Failed(it, "diag-$it") }

        for (enabled in listOf(false, true)) {
            for (auth in authStates) {
                val authBlocks = auth != McpAuthenticationState.NotConfigured && auth != McpAuthenticationState.Authorized
                for (conn in connections) {
                    val managed = McpManagedServerState(
                        serverName = "srv",
                        transport = McpTransportKind.StreamableHttp,
                        enabled = enabled,
                        authentication = auth,
                        connection = conn,
                        toolCount = 5,
                    )
                    val projected = managed.asMcpServerSettingsState()
                    val expected = when {
                        !enabled -> McpServerSettingsStatus.Disabled
                        authBlocks || conn == McpClientState.AuthenticationBlocked ->
                            McpServerSettingsStatus.AuthenticationBlocked(auth, (conn as? McpClientState.Failed)?.diagnostic)
                        conn == McpClientState.Initializing -> McpServerSettingsStatus.Initializing
                        conn == null || conn == McpClientState.Connecting -> McpServerSettingsStatus.Connecting
                        conn == McpClientState.Healthy -> McpServerSettingsStatus.Healthy(5)
                        conn is McpClientState.Failed -> McpServerSettingsStatus.Failed(conn.reason, conn.diagnostic)
                        conn == McpClientState.Closed -> McpServerSettingsStatus.Closed
                        else -> error("Unhandled case")
                    }
                    assertEquals(expected, projected.status, "enabled=$enabled auth=$auth conn=$conn")
                }
            }
        }
    }

    test("AccountUsageState flags truth table across all SettingsAccountUsageState variants x closed x credits") {
        val credit = CodexRateLimitResetCredit("c1", null, null)
        val snapWithCredits = usageSnapshotWith(count = 1L, credits = listOf(credit))
        val snapCountOnly = usageSnapshotWith(count = 2L, credits = null)
        val snapEmpty = usageSnapshotWith(count = 0L, credits = emptyList())

        val cases = listOf(
            SettingsAccountUsageState.Unavailable to Triple(false, false, false),
            SettingsAccountUsageState.Loading() to Triple(true, false, false),
            SettingsAccountUsageState.Loading(snapWithCredits) to Triple(true, false, false),
            SettingsAccountUsageState.Redeeming(snapWithCredits) to Triple(true, false, false),
            SettingsAccountUsageState.Failed("err") to Triple(true, true, false),
            SettingsAccountUsageState.Failed("err", snapWithCredits) to Triple(true, true, false),
            SettingsAccountUsageState.Available(snapWithCredits) to Triple(true, true, true),
            SettingsAccountUsageState.Available(snapCountOnly) to Triple(true, true, true),
            SettingsAccountUsageState.Available(snapEmpty) to Triple(true, true, false),
            SettingsAccountUsageState.Available(usageSnapshotWith(null, listOf(credit))) to Triple(true, true, true),
            SettingsAccountUsageState.Available(usageSnapshotWith(0L, listOf(credit))) to Triple(true, true, true),
            SettingsAccountUsageState.Available(usageSnapshotWith(null, null)) to Triple(true, true, false),
        )
        for ((usage, expectedOpen) in cases) {
            val openState = AccountUsageState(usage = usage, closed = false)
            assertEquals(expectedOpen, Triple(openState.actionsVisible, openState.refreshEnabled, openState.resetEnabled), "open $usage")
            val closedState = AccountUsageState(usage = usage, closed = true)
            assertEquals(Triple(false, false, false), Triple(closedState.actionsVisible, closedState.refreshEnabled, closedState.resetEnabled), "closed $usage")
        }
    }

    test("Application Preferences pairs every new-line key with its submit key") {
        // Every NewLineKey maps to a distinct SubmitKey whose inverse returns the exact NewLineKey.
        assertEquals(NewLineKey.entries.size, SubmitKey.entries.size)
        for (newLine in NewLineKey.entries) {
            val submit = newLine.submitKey
            assertEquals(newLine, submit.newLineKey, "round-trip for $newLine")
            assertEquals(submit, ApplicationPreferencesState(28, 24, newLine).submitKey)
        }
        assertEquals(SubmitKey.Enter, NewLineKey.ShiftEnter.submitKey)
        assertEquals(SubmitKey.CtrlEnter, NewLineKey.Enter.submitKey)
    }

    test("BuiltInContextSource preserves the canonical five-source presentation order") {
        assertEquals(
            listOf(
                BuiltInContextSource.AgentsHome,
                BuiltInContextSource.KodexHome,
                BuiltInContextSource.CodexHome,
                BuiltInContextSource.GitRoot,
                BuiltInContextSource.WorkingDirectory,
            ),
            BuiltInContextSource.entries.toList(),
        )
    }
}

val settingsPanelsTruthTableTest by testSuite {
    test("Context Sources: all five built-in toggles, ContextPathEvaluation.Failure, and list rejection truth table") {
        runTest {
            val ports = TruthContextPorts()
            val vm = createContextSourceSettingsViewModel(ports, backgroundScope)
            try {
                // Toggle all 5 built-ins in enum order; each captures exact current expected baseline.
                for (source in BuiltInContextSource.entries) {
                    vm.setBuiltInEnabled(source, false)
                }
                assertEquals(
                    BuiltInContextSource.entries.map { Triple(it, true, false) },
                    ports.builtInCalls,
                )

                // Rejected list commands report shared failure without throwing.
                ports.listAdmission = SettingsWriteAdmission.Rejected("Queue full.")
                ports.sources.value = ports.sources.value.copy(
                    customSources = listOf(AgentContextCustomSource("/exact")),
                )
                vm.setBuiltInEnabled(BuiltInContextSource.GitRoot, false)
                vm.setCustomEnabled("/exact", false)
                vm.removeCustom("/exact")
                assertEquals(3, ports.failures.size)

                // Non-matching custom path does not call port or report failure.
                vm.setCustomEnabled("/non-existent", false)
                vm.removeCustom("/non-existent")
                assertEquals(3, ports.failures.size)

                // ContextPathEvaluation.Failure retains draft and shows safe evaluation message.
                ports.evalResult = ContextPathEvaluation.Failure(ContextPathEvaluationFailure.EnvironmentUnavailable)
                vm.add()
                val token = assertIs<ContextSourceSettingsDialog.Adding>(vm.state.value.dialog).token
                vm.updateDraft(token, "/some/path")
                vm.save(token)
                runCurrent()
                val adding = assertIs<ContextSourceSettingsDialog.Adding>(vm.state.value.dialog)
                assertEquals("/some/path", adding.draft)
                assertEquals("Could not evaluate '/some/path': the backend environment is unavailable.", adding.error)
                assertEquals(3, ports.failures.size)
            } finally {
                vm.close()
            }
        }
    }

    test("Hook Settings: environment selection, validation matrix, supportedTypes subset, and delete rejection") {
        runTest {
            val revoked = panelEnv("env-revoked", EnvironmentStatus.Revoked)
            val offline = panelEnv("env-offline", EnvironmentStatus.Offline)
            val online = panelEnv("env-online", EnvironmentStatus.Online)
            val existingOnRevoked = NotificationHook(
                "legacy", setOf(NotificationHookType.StopAssistantMessage), "echo legacy", "env-revoked",
            )
            val ports = TruthHookPorts(
                initialHooks = listOf(existingOnRevoked),
                initialEnvs = listOf(revoked, offline, online),
                supportedTypes = setOf(NotificationHookType.StopAssistantMessage),
            )
            val vm = createHookSettingsViewModel(ports, backgroundScope)
            try {
                // Add skips Revoked environment and picks first non-revoked (Offline) as default.
                vm.add()
                val addEditor = assertIs<HookSettingsDialog.Editing>(vm.state.value.dialog)
                assertEquals("env-offline", addEditor.draft.environmentId)
                assertEquals(setOf(NotificationHookType.StopAssistantMessage), addEditor.draft.types)

                // Validation matrix for Add: revoked target, unknown target, unsupported type.
                vm.updateDraft(addEditor.token) {
                    it.copy(name = "h1", command = "echo 1", environmentId = "env-revoked")
                }
                vm.save(addEditor.token)
                assertEquals("Target environment is unavailable.", assertIs<HookSettingsDialog.Editing>(vm.state.value.dialog).error)

                vm.updateDraft(addEditor.token) {
                    it.copy(environmentId = "env-missing")
                }
                vm.save(addEditor.token)
                assertEquals("Target environment is unavailable.", assertIs<HookSettingsDialog.Editing>(vm.state.value.dialog).error)

                vm.updateDraft(addEditor.token) {
                    it.copy(environmentId = "env-online", types = setOf(NotificationHookType.AskUserCreated))
                }
                vm.save(addEditor.token)
                assertEquals("Unsupported Hook type for this owner.", assertIs<HookSettingsDialog.Editing>(vm.state.value.dialog).error)
                assertTrue(ports.saved.isEmpty())

                // Editing an existing hook whose environment is now revoked STILL allows saving if environmentId is unchanged.
                vm.details("legacy")
                val detailsToken = assertIs<HookSettingsDialog.Details>(vm.state.value.dialog).token
                vm.edit(detailsToken)
                val editToken = assertIs<HookSettingsDialog.Editing>(vm.state.value.dialog).token
                vm.updateDraft(editToken) { it.copy(command = "echo updated") }
                vm.save(editToken)
                assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
                assertEquals("env-revoked", ports.saved.single().environmentId)
                assertEquals("echo updated", ports.saved.single().command)

                // Delete rejection keeps Deleting dialog open with exact rejection error.
                ports.deleteAdmission = SettingsWriteAdmission.Rejected("Delete blocked.")
                vm.details("legacy")
                vm.requestDelete(assertIs<HookSettingsDialog.Details>(vm.state.value.dialog).token)
                val delToken = assertIs<HookSettingsDialog.Deleting>(vm.state.value.dialog).token
                vm.confirmDelete(delToken)
                val stillDeleting = assertIs<HookSettingsDialog.Deleting>(vm.state.value.dialog)
                assertSame(delToken, stillDeleting.token)
                assertEquals("Delete blocked.", stillDeleting.error)
            } finally {
                vm.close()
            }
        }
    }

    test("MCP Settings: HTTP/OAuth/secret parsing matrix, redaction, transport switch, and stdio environment rules") {
        runTest {
            val online = panelEnv("env-online", EnvironmentStatus.Online)
            val offline = panelEnv("env-offline", EnvironmentStatus.Offline)
            val revoked = panelEnv("env-revoked", EnvironmentStatus.Revoked)
            val ports = TruthMcpPorts()
            val vm = createMcpSettingsViewModel(ports, backgroundScope)
            try {
                vm.add()
                val token = assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).token

                // Invalid header syntax cases.
                val badHeaders = listOf(
                    "NO_SEPARATOR" to "Each secret entry must use KEY=value.",
                    "=value" to "Each secret entry must use KEY=value.",
                    "  =value" to "Each secret entry must use KEY=value.",
                    "A=1; A=2" to "Secret entry names must be unique.",
                )
                for ((hdr, expectedErr) in badHeaders) {
                    vm.updateDraft(token) {
                        it.copy(name = "srv", transport = McpTransportKind.StreamableHttp, httpUrl = "https://a.test/mcp", headers = hdr)
                    }
                    vm.save(token)
                    assertEquals(expectedErr, assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).error, "headers=$hdr")
                }

                // OAuth enabled with blank redirectUri fails.
                vm.updateDraft(token) {
                    it.copy(headers = "", oauthEnabled = true, oauthRedirect = "   ")
                }
                vm.save(token)
                assertEquals("OAuth redirect URI is required.", assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).error)

                // Secret redaction in McpEditorDraft.toString().
                vm.updateDraft(token) {
                    it.copy(
                        name = "  docs  ",
                        httpUrl = "  https://docs.test/mcp  ",
                        headers = "Authorization=<keep>; X-Token=secret=with=eq",
                        oauthEnabled = true,
                        oauthClientId = " cid ",
                        oauthClientSecret = "top-secret-value",
                        oauthRedirect = " https://cb.test/oauth ",
                        oauthAuthorizationEndpoint = " https://auth.test/authorize ",
                        oauthTokenEndpoint = " https://auth.test/token ",
                        oauthResource = " https://docs.test ",
                        oauthScopes = " read , , write ",
                        command = "preserved-stdio-cmd",
                    )
                }
                val draftText = assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).draft.toString()
                assertFalse("top-secret-value" in draftText, draftText)
                assertFalse("secret=with=eq" in draftText, draftText)

                // Stdio validates the selected environment without discarding the HTTP/OAuth draft.
                val environments = listOf(online, offline, revoked)
                val stdioCases = listOf(
                    null to "A stdio environment is required.",
                    "env-missing" to "Select an available stdio environment.",
                    "env-revoked" to "Select an available stdio environment.",
                )
                for ((environmentId, expectedError) in stdioCases) {
                    vm.updateDraft(token) { it.copy(transport = McpTransportKind.Stdio, stdioEnvironmentId = environmentId) }
                    vm.save(token, environments)
                    assertEquals(expectedError, assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).error)
                }
                assertTrue(ports.saved.isEmpty())
                vm.updateDraft(token) { it.copy(stdioEnvironmentId = "env-offline") }
                assertEquals(
                    "preserved-stdio-cmd",
                    assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).draft.command,
                )
                vm.updateDraft(token) { it.copy(transport = McpTransportKind.StreamableHttp) }
                vm.save(token, environments)
                assertEquals(McpSettingsDialog.Hidden, vm.state.value.dialog)

                val savedHttp = assertIs<McpServerDraft.StreamableHttp>(ports.saved.single())
                assertEquals("docs", savedHttp.serverName)
                assertEquals("https://docs.test/mcp", savedHttp.configuration.url)
                assertEquals(
                    mapOf(
                        "Authorization" to McpSecretDraft.Keep,
                        "X-Token" to McpSecretDraft.Replace("secret=with=eq"),
                    ),
                    savedHttp.configuration.headers,
                )
                val savedOauth = assertNotNull(savedHttp.configuration.oauth)
                assertEquals("cid", savedOauth.clientId)
                assertEquals(McpSecretDraft.Replace("top-secret-value"), savedOauth.clientSecret)
                assertEquals("https://cb.test/oauth", savedOauth.redirectUri)
                assertEquals("https://auth.test/authorize", savedOauth.authorizationEndpoint)
                assertEquals("https://auth.test/token", savedOauth.tokenEndpoint)
                assertEquals("https://docs.test", savedOauth.resource)
                assertEquals(listOf("read", "write"), savedOauth.scopes)

                vm.add()
                val stdioToken = assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).token
                vm.updateDraft(stdioToken) {
                    it.copy(
                        name = "local",
                        transport = McpTransportKind.Stdio,
                        command = "  run-mcp --stdio  ",
                        stdioEnvironmentId = "env-offline",
                    )
                }
                vm.save(stdioToken, environments)
                val savedStdio = assertIs<McpServerDraft.Stdio>(ports.saved[1])
                assertEquals("env-offline", savedStdio.configuration.environmentId)
                assertEquals("  run-mcp --stdio  ", savedStdio.configuration.command)

                // setEnabled Rejected reports shared failure and releases handle.
                ports.serverAdmission = SettingsWriteAdmission.Rejected("Queue rejected.")
                vm.details("existing")
                vm.setEnabled(assertIs<McpSettingsDialog.Details>(vm.state.value.dialog).token, false)
                assertEquals(1, ports.failures.size)
                assertEquals(1, ports.serverHandles.single().releases)

                // confirmDelete Rejected retains Deleting dialog with exact error.
                vm.requestDelete(assertIs<McpSettingsDialog.Details>(vm.state.value.dialog).token)
                val delToken = assertIs<McpSettingsDialog.Deleting>(vm.state.value.dialog).token
                vm.confirmDelete(delToken)
                assertEquals("Queue rejected.", assertIs<McpSettingsDialog.Deleting>(vm.state.value.dialog).error)

                // Explicit cancel before startLogin completes cancels the returned attempt and emits no URL effect.
                val loginGate = CompletableDeferred<Unit>()
                val effects = mutableListOf<McpSettingsEffect>()
                val effectJob = backgroundScope.launch { vm.effects.collect { effects += it } }
                ports.loginStartGate = loginGate
                vm.details("existing")
                val detToken = assertIs<McpSettingsDialog.Details>(vm.state.value.dialog).token
                vm.login(detToken)
                try {
                    runCurrent()
                    assertTrue(ports.loginStarted.isCompleted)
                    vm.cancelLogin(detToken)
                    loginGate.complete(Unit)
                    runCurrent()
                    assertTrue(effects.isEmpty())
                    val attempt = ports.logins.single()
                    assertEquals("existing", attempt.serverName)
                    assertEquals(1, attempt.cancellations)
                    assertEquals(1, attempt.releases)
                } finally {
                    loginGate.complete(Unit)
                    effectJob.cancel()
                }
            } finally {
                vm.close()
            }
        }
    }

    test("New Session Defaults: Responses/ACP provider matrix, revoked environment rejection, and null provider clearing") {
        runTest {
            val ports = TruthDefaultsPorts()
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                // Non-LLM provider excluded from providerOptions.
                assertEquals(listOf("prov-a", "prov-b"), vm.state.value.providerOptions.map { it.id })
                // Initial Responses default has providerId=null -> picks first LLM catalog's models + orphan current model.
                assertEquals(listOf("a-1", "a-2", "orphan"), vm.state.value.modelOptions.map { it.value })
                assertFalse(vm.state.value.selectedProviderUnavailable)

                // Revoked and unknown environments are rejected without admission.
                vm.updateDefaultEnvironment(0, "env-revoked")
                vm.updateDefaultEnvironment(0, "env-unknown")
                assertTrue(ports.executionAdmissions.isEmpty())

                // Selecting a Responses provider adapts incompatible model to target's first model.
                vm.updateProvider(0, "prov-b")
                assertEquals(
                    Triple(ports.defaults.value, null, AgentProviderSelection.Responses("prov-b", OpenAiModelId("b-1"))),
                    ports.executionAdmissions.single(),
                )

                // Clearing providerId on Responses admits providerId=null; blank string is a no-op.
                ports.defaults.value = KodexNewSessionSettings(
                    providerConfig = AgentProviderSelection.Responses("prov-b", OpenAiModelId("b-1")),
                )
                runCurrent()
                val rev = vm.state.value.revision
                vm.updateProvider(rev, "   ")
                assertEquals(1, ports.executionAdmissions.size)
                vm.updateProvider(rev, null)
                assertEquals(
                    Triple(ports.defaults.value, null, AgentProviderSelection.Responses(null, OpenAiModelId("b-1"))),
                    ports.executionAdmissions.last(),
                )

                // All 4 standard fields preserve exact baselines on admission.
                vm.updateModel(rev, OpenAiModelId("b-2"))
                vm.updateReasoningEffort(rev, ReasoningEffort.XHigh)
                vm.updateServiceTier(rev, ServiceTier.Ultrafast)
                vm.updateRequestUserInputMode(rev, RequestUserInputMode.NoQuestion)
                assertEquals(
                    listOf<Pair<String, Pair<Any, Any>>>(
                        "model" to (OpenAiModelId("b-1") to OpenAiModelId("b-2")),
                        "effort" to (ReasoningEffort.Medium to ReasoningEffort.XHigh),
                        "tier" to (ServiceTier.Default to ServiceTier.Ultrafast),
                        "questions" to (RequestUserInputMode.AskUser to RequestUserInputMode.NoQuestion),
                    ),
                    ports.fieldAdmissions,
                )
                assertEquals(ports.defaults.value, vm.state.value.settings)

                // ACP mode ignores Responses-only field updates (model/effort/tier) while still admitting questions.
                ports.defaults.value = KodexNewSessionSettings(
                    defaultEnvironmentId = "env-online",
                    providerConfig = AgentProviderConfig.Acp("acp-1"),
                )
                runCurrent()
                val acpRev = vm.state.value.revision
                val beforeCount = ports.fieldAdmissions.size
                vm.updateModel(acpRev, OpenAiModelId("ignored"))
                vm.updateReasoningEffort(acpRev, ReasoningEffort.Low)
                vm.updateServiceTier(acpRev, ServiceTier.Flex)
                vm.updateRequestUserInputMode(acpRev, RequestUserInputMode.NoQuestion)
                assertEquals(
                    listOf<Pair<String, Pair<Any, Any>>>(
                        "questions" to (RequestUserInputMode.AskUser to RequestUserInputMode.NoQuestion),
                    ),
                    ports.fieldAdmissions.drop(beforeCount),
                )
            } finally {
                vm.close()
            }
        }
    }

    test("Authentication Settings rejects blank identifiers and gates rename and logout while renaming") {
        runTest {
            val ports = TruthAuthPorts()
            val vm = createAuthenticationSettingsViewModel(ports, backgroundScope)
            try {
                // Blank id / blank label guards are silent no-ops.
                vm.requestRelogin("  ")
                vm.requestLogout("  ", "Label")
                vm.renameCredential("  ", "New")
                vm.renameCredential("cred-1", "   ")
                assertTrue(ports.loginTargets.isEmpty())
                assertNull(vm.state.value.confirmation)
                assertTrue(ports.renames.isEmpty())

                // requestAddCredential normalizes blank label to null and trims non-blank labels.
                vm.requestAddCredential("   ")
                vm.requestAddCredential("  Personal  ")
                assertEquals(
                    listOf<OpenAiOAuthTarget>(OpenAiOAuthTarget.CreateNew(null), OpenAiOAuthTarget.CreateNew("Personal")),
                    ports.loginTargets,
                )

                // While Renaming is in-flight: rename & requestLogout blocked, select/add/relogin still allowed.
                val renameGate = CompletableDeferred<Unit>()
                ports.renameGate = renameGate
                vm.renameCredential("cred-1", "  Trimmed  ")
                runCurrent()
                assertEquals(SettingsAuthenticationOperationState.Renaming, vm.state.value.operation)
                vm.renameCredential("cred-2", "Blocked")
                vm.requestLogout("cred-2", "Secondary")
                assertNull(vm.state.value.confirmation)
                assertTrue(vm.selectCredential("cred-2"))
                vm.requestAddCredential("During rename")
                vm.requestRelogin("cred-2")
                assertEquals(listOf<String?>("cred-2"), ports.selected)
                assertEquals(
                    listOf<OpenAiOAuthTarget>(
                        OpenAiOAuthTarget.CreateNew("During rename"),
                        OpenAiOAuthTarget.Relogin("cred-2"),
                    ),
                    ports.loginTargets.drop(2),
                )
                vm.dismissFailure() // Does NOT reset Renaming to Idle.
                assertEquals(SettingsAuthenticationOperationState.Renaming, vm.state.value.operation)
                renameGate.complete(Unit)
                runCurrent()
                assertEquals(SettingsAuthenticationOperationState.Idle, vm.state.value.operation)
                assertEquals(listOf("cred-1" to "Trimmed"), ports.renames)
            } finally {
                vm.close()
            }
        }
    }

    test("Usage Reset requires explicit selection and does not replay a failed consume") {
        runTest {
            val credit = CodexRateLimitResetCredit("c-1", null, null, "Full reset", "Reset limits.")
            val deps = TruthUsageResetDeps(SettingsAccountUsageState.Available(usageSnapshotWith(1L, listOf(credit))))
            val vm = createUsageResetViewModel(deps, this)
            try {
                // Hidden: only show() transitions out.
                vm.select("c-1")
                vm.back()
                vm.retry()
                vm.refreshChoices()
                vm.dismiss()
                assertEquals(UsageResetState.Hidden, vm.state.value)

                // Choosing: back/retry/refreshChoices are no-ops; select transitions to Confirming without consuming.
                vm.show()
                assertIs<UsageResetState.Choosing>(vm.state.value)
                vm.back()
                vm.retry()
                vm.refreshChoices()
                assertIs<UsageResetState.Choosing>(vm.state.value)
                assertTrue(deps.consumed.isEmpty())

                // Confirming: retry/refreshChoices are no-ops; back returns to Choosing.
                vm.select("c-1")
                val confirming = assertIs<UsageResetState.Confirming>(vm.state.value)
                vm.retry()
                vm.refreshChoices()
                assertSame(confirming, vm.state.value)

                // ConsumeFailed: never replays confirm; requires explicit retry -> Choosing.
                deps.consumeError = IllegalStateException("timeout")
                vm.confirm(confirming)
                runCurrent()
                assertIs<UsageResetState.ConsumeFailed>(vm.state.value)
                assertEquals(listOf("c-1"), deps.consumed)
                assertEquals(1, deps.refreshes)
                vm.confirm(confirming)
                vm.back()
                vm.refreshChoices()
                runCurrent()
                assertIs<UsageResetState.ConsumeFailed>(vm.state.value)
                assertEquals(1, deps.consumed.size)

                vm.retry()
                assertIs<UsageResetState.Choosing>(vm.state.value)
                assertEquals(1, deps.consumed.size)
            } finally {
                vm.close()
            }
        }
    }

    test("Application Preferences clamps widths for display and sends exact key admissions") {
        runTest {
            val deps = TruthPreferencesDeps()
            val vm = createApplicationPreferencesViewModel(deps, backgroundScope)
            try {
                val widthCases = listOf(Int.MIN_VALUE to 4, 0 to 4, 3 to 4, 4 to 4, 5 to 5, 28 to 28, Int.MAX_VALUE to Int.MAX_VALUE)
                for ((raw, expected) in widthCases) {
                    deps.widths.value = raw to raw
                    runCurrent()
                    assertEquals(expected, vm.state.value.leftWidth, "left raw=$raw")
                    assertEquals(expected, vm.state.value.rightWidth, "right raw=$raw")
                    // Clamping is display-only: never writes back to source.
                    assertEquals(raw to raw, deps.widths.value)
                }
                assertTrue(deps.resizes.isEmpty())

                // Both menus admit exact canonical NewLineKey without optimistic state change.
                vm.setNewLineKey(NewLineKey.Enter)
                vm.setNewLineKey(NewLineKey.ShiftEnter)
                vm.setSubmitKey(SubmitKey.CtrlEnter)
                vm.setSubmitKey(SubmitKey.Enter)
                assertEquals(
                    listOf(NewLineKey.Enter, NewLineKey.ShiftEnter, NewLineKey.Enter, NewLineKey.ShiftEnter),
                    deps.keys,
                )
                assertEquals(NewLineKey.ShiftEnter, vm.state.value.newLineKey)
            } finally {
                vm.close()
            }
        }
    }
}

private fun panelEnv(id: String, status: EnvironmentStatus) = EnvironmentDescriptor(
    environmentId = EnvironmentId(id),
    displayName = id,
    osPlatform = OsPlatform.Linux,
    hostname = id,
    capabilities = EnvironmentCapabilities(),
    status = status,
)

private fun usageSnapshotWith(count: Long?, credits: List<CodexRateLimitResetCredit>?) = CodexAccountUsageSnapshot(
    rateLimits = emptyList(),
    resetCredits = CodexRateLimitResetCredits(count, credits),
    tokenUsage = CodexAccountTokenUsage(lifetimeTokens = 100L),
    fetchedAt = Instant.parse("2026-10-02T00:00:00Z"),
)

private class TruthContextPorts : ContextSourceSettingsDependencies {
    override val sources = MutableStateFlow(AgentContextSourceSettings())
    override val operationFailure = MutableStateFlow(false)
    var evalResult: ContextPathEvaluation = ContextPathEvaluation.Evaluated(ContextPathComparison("/p", false), emptyList())
    override val pathPolicy = ContextSourcePathPolicy { _, _ -> evalResult }
    var listAdmission: SettingsWriteAdmission = SettingsWriteAdmission.Accepted
    val builtInCalls = mutableListOf<Triple<BuiltInContextSource, Boolean, Boolean>>()
    val failures = mutableListOf<Throwable>()

    override fun setBuiltInEnabled(source: BuiltInContextSource, expected: Boolean, enabled: Boolean): SettingsWriteAdmission {
        builtInCalls += Triple(source, expected, enabled)
        return listAdmission
    }
    override fun replaceCustomSources(expected: List<AgentContextCustomSource>, updated: List<AgentContextCustomSource>) = listAdmission
    override fun setCustomEnabled(original: AgentContextCustomSource, enabled: Boolean) = listAdmission
    override fun removeCustom(original: AgentContextCustomSource) = listAdmission
    override fun reportFailure(failure: Throwable) { failures += failure; operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}

private class TruthHookPorts(
    initialHooks: List<NotificationHook>,
    initialEnvs: List<EnvironmentDescriptor>,
    override val supportedTypes: Set<NotificationHookType>,
) : HookSettingsDependencies {
    override val hooks = MutableStateFlow(initialHooks)
    override val environments = MutableStateFlow(initialEnvs)
    override val operationFailure = MutableStateFlow(false)
    val saved = mutableListOf<NotificationHook>()
    var deleteAdmission: SettingsWriteAdmission = SettingsWriteAdmission.Accepted

    override fun captureEditor(name: String?): HookEditHandle? {
        val orig = name?.let { n -> hooks.value.find { it.name == n } ?: return null }
        return object : HookEditHandle {
            override val original = orig
            override fun save(updated: NotificationHook): SettingsWriteAdmission {
                saved += updated
                return SettingsWriteAdmission.Accepted
            }
            override fun release() = Unit
        }
    }
    override fun delete(original: NotificationHook): SettingsWriteAdmission = deleteAdmission
    override fun reportFailure(failure: Throwable) { operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}

private class TruthMcpPorts : McpSettingsDependencies {
    override val servers = MutableStateFlow(
        listOf(
            McpManagedServerState(
                "existing", McpTransportKind.StreamableHttp, true,
                McpAuthenticationState.LoginRequired, McpClientState.AuthenticationBlocked, 0,
            ).asMcpServerSettingsState(),
        ),
    )
    override val operationFailure = MutableStateFlow(false)
    val saved = mutableListOf<McpServerDraft>()
    val failures = mutableListOf<Throwable>()
    val serverHandles = mutableListOf<ServerHandle>()
    val logins = mutableListOf<LoginAttempt>()
    var serverAdmission: SettingsWriteAdmission = SettingsWriteAdmission.Accepted
    var loginStartGate: CompletableDeferred<Unit>? = null
    val loginStarted = CompletableDeferred<Unit>()

    override fun captureEditor(serverName: String?): McpEditHandle = object : McpEditHandle {
        override val originalName = serverName
        override val initialDraft: McpServerDraft? = null
        override fun save(draft: McpServerDraft): SettingsWriteAdmission {
            saved += draft
            return SettingsWriteAdmission.Accepted
        }
        override fun release() = Unit
    }

    override fun captureServer(serverName: String): McpServerHandle =
        ServerHandle(serverName).also(serverHandles::add)

    inner class ServerHandle(override val serverName: String) : McpServerHandle {
        var releases = 0
        override fun delete(): SettingsWriteAdmission = serverAdmission
        override fun setEnabled(enabled: Boolean): SettingsWriteAdmission = serverAdmission
        override fun release() { releases++ }
    }

    override suspend fun startLogin(serverName: String, interactionScope: CoroutineScope): McpSettingsLogin {
        loginStarted.complete(Unit)
        // Model a port that returns an allocated attempt even after its caller is cancelled.
        loginStartGate?.let { withContext(NonCancellable) { it.await() } }
        return LoginAttempt(serverName).also(logins::add)
    }

    class LoginAttempt(override val serverName: String) : McpSettingsLogin {
        override val authorizationUrl = "https://oauth.invalid/start"
        var cancellations = 0
        var releases = 0
        override suspend fun awaitCompletion() = Unit
        override fun release() { releases++ }
        override fun cancel() { cancellations++ }
    }

    override suspend fun reconnect(serverName: String) = Unit
    override suspend fun logout(serverName: String) = Unit
    override fun reportFailure(failure: Throwable) { failures += failure; operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}

private class TruthDefaultsPorts : NewSessionDefaultsDependencies {
    override val defaults = MutableStateFlow(
        KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("orphan"))),
    )
    override val providerCatalogs = MutableStateFlow(
        listOf(
            provCatalog("prov-a", listOf("a-1", "a-2"), setOf(ProviderCapability.Llm)),
            provCatalog("prov-b", listOf("b-1", "b-2"), setOf(ProviderCapability.Llm)),
            provCatalog("img-only", listOf("img-1"), setOf(ProviderCapability.Image)),
        ),
    )
    override val operationFailure = MutableStateFlow(false)
    override val environments = MutableStateFlow(
        listOf(
            panelEnv("env-online", EnvironmentStatus.Online),
            panelEnv("env-revoked", EnvironmentStatus.Revoked),
        ),
    )
    override val acpClients = MutableStateFlow(
        listOf(
            AcpClientConfig("acp-1", "acp-1", "env-online", command = "acp", online = true, updatedAt = Instant.fromEpochMilliseconds(0)),
        ),
    )
    val executionAdmissions = mutableListOf<Triple<KodexNewSessionSettings, String?, AgentProviderSelection>>()
    val fieldAdmissions = mutableListOf<Pair<String, Pair<Any, Any>>>()

    override fun admitExecutionDefaults(expected: KodexNewSessionSettings, environmentId: String?, providerConfig: AgentProviderSelection): Boolean {
        executionAdmissions += Triple(expected, environmentId, providerConfig)
        return true
    }
    override fun admitModel(expected: OpenAiModelId, requested: OpenAiModelId): Boolean {
        fieldAdmissions += "model" to (expected to requested)
        return true
    }
    override fun admitReasoningEffort(expected: ReasoningEffort, requested: ReasoningEffort): Boolean {
        fieldAdmissions += "effort" to (expected to requested)
        return true
    }
    override fun admitServiceTier(expected: ServiceTier, requested: ServiceTier): Boolean {
        fieldAdmissions += "tier" to (expected to requested)
        return true
    }
    override fun admitRequestUserInputMode(expected: RequestUserInputMode, requested: RequestUserInputMode): Boolean {
        fieldAdmissions += "questions" to (expected to requested)
        return true
    }
    override fun reportFailure(failure: Throwable) { operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}

private fun provCatalog(id: String, models: List<String>, capabilities: Set<ProviderCapability>) = ProviderCatalogEntry(
    provider = ProviderSummary(
        id = id,
        label = id,
        protocol = ProviderProtocol.CodexApi,
        capabilities = capabilities,
        compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
        baseUrl = "https://relay.example/v1",
        updatedAt = Instant.fromEpochMilliseconds(0L),
    ),
    models = models.map { ModelInfo(OpenAiModelId(it), it) },
    catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, models.size),
)

private class TruthAuthPorts : AuthenticationSettingsDependencies {
    private val now = Instant.fromEpochSeconds(1_700_000_000)
    override val activeCredentialId = MutableStateFlow<String?>("cred-1")
    override val credentials = MutableStateFlow(
        listOf(
            credential("cred-1", "Primary", "a@example.test"),
            credential("cred-2", "Secondary", "b@example.test"),
        ),
    )
    override val authentication =
        MutableStateFlow<SettingsAuthenticationState>(SettingsAuthenticationState.Authenticated("a@example.test"))
    override val operationFailure = MutableStateFlow(false)
    val loginTargets = mutableListOf<OpenAiOAuthTarget>()
    val renames = mutableListOf<Pair<String, String>>()
    val selected = mutableListOf<String?>()
    var renameGate: CompletableDeferred<Unit>? = null

    private fun credential(id: String, label: String, email: String) = CloudOpenAiCredentialSummary(
        id = id,
        label = label,
        authMode = "chatgpt",
        email = email,
        status = CloudOpenAiCredentialStatus.Active,
        lastRefreshAt = now,
        updatedAt = now,
    )

    override fun selectCredential(credentialId: String?): Boolean {
        selected += credentialId
        return true
    }
    override suspend fun renameCredential(id: String, label: String): CloudOpenAiCredentialSummary {
        renameGate?.await()
        renames += id to label
        return credentials.value.first { it.id == id }.copy(label = label)
    }
    override suspend fun remove(credentialId: String) = Unit
    override fun openLogin(target: OpenAiOAuthTarget) { loginTargets += target }
    override fun reportFailure(failure: Throwable) { operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}

private class TruthUsageResetDeps(initial: SettingsAccountUsageState) : UsageResetDependencies {
    override val usage = MutableStateFlow(initial)
    val consumed = mutableListOf<String>()
    var refreshes = 0
    var consumeError: Throwable? = null

    override suspend fun consume(creditId: String): CodexRateLimitResetOutcome {
        consumed += creditId
        consumeError?.let { throw it }
        return CodexRateLimitResetOutcome.Reset
    }
    override suspend fun refreshUsage() { refreshes++ }
}

private class TruthPreferencesDeps : ApplicationPreferencesDependencies {
    override val widths = MutableStateFlow(28 to 24)
    override val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
    override val operationFailure = MutableStateFlow(false)
    val resizes = mutableListOf<Pair<Int, Int>>()
    val keys = mutableListOf<NewLineKey>()

    override fun setLeftWidth(columns: Int) { resizes += columns to widths.value.second }
    override fun setRightWidth(columns: Int) { resizes += widths.value.first to columns }
    override fun setNewLineKey(newLineKey: NewLineKey): Boolean { keys += newLineKey; return true }
    override fun reportFailure(failure: Throwable) { operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}
