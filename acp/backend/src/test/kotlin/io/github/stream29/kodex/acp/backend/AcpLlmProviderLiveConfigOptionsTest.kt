package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderLiveConfigOptionsTest {
    @Test
    fun safePointReconcilesOnlyAnAttachedMatchingSessionWithoutWritingHistory() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(openConfigValue = "old")
        withProvider(host, { wire }) { provider ->
            val key = host.bridgeKey()
            val overrides = mapOf("model" to "confirmed")
            assertNull(reconcileLiveConfigOptions(key, "ext-live", overrides))
            assertTrue(wire.methods.isEmpty())
            val running = async { request(provider, host, host.accept(user("Prepare"))) }
            val prompt = wire.prompts.receive()
            val reconciliation = async { reconcileLiveConfigOptions(key, "ext-live", overrides) }
            runCurrent()
            assertFalse(reconciliation.isCompleted)
            assertEquals(0, wire.methods.count { it == "session/set_config_option" })
            wire.answer(prompt, "Ready")
            assertEquals(RequestFinish.Finish, running.await())
            val before = host.currentFrontier()
            val options = reconciliation.await().orEmpty()
            assertNull(reconcileLiveConfigOptions(key, "different-session", overrides))
            assertEquals("confirmed", options.single().currentValue)
            assertEquals(options, reconcileLiveConfigOptions(key, "ext-live", overrides))
            assertEquals(1, wire.methods.count { it == "session/set_config_option" })
            assertEquals(1, wire.methods.count { it == "session/resume" })
            assertEquals(before, host.currentFrontier())
            assertEquals("old", assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions.single().currentValue)
            assertEquals(options, observeConfigOptions(key).first { it == options })
        }
    }

    @Test
    fun spawnDuringAcpToolSettlementKeepsTheBridgeOutputAndCompactionHistory() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(advertiseCompact = true, onPrompt = { prompt ->
            if (prompt.texts == listOf("/compact")) complete(prompt, "end_turn")
        })
        val settling = CompletableDeferred<Unit>()
        val allowSettlement = CompletableDeferred<Unit>()
        val spawned = StableSubagentCreatedEvent(AgentId(2), "Reviewer")
        val tailSpawn = StableSubagentCreatedEvent(AgentId(3), "Verifier")
        host.beforeSettlePending = {
            settling.complete(Unit)
            allowSettlement.await()
        }
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            wire.update(prompt.sid, """
                {"sessionUpdate":"tool_call","toolCallId":"spawn","title":"kodex agent spawn",
                 "kind":"other","status":"in_progress"}
            """.trimIndent())
            runCurrent()
            val before = host.currentFrontier()
            assertEquals("spawn", assertIs<PendingAcpToolCall>(
                host.storage.getUnstableAtOrNull(before.mainTrackIndex)?.single(),
            ).toolCallId)
            val spawnIndex = assertNotNull(host.storage.patchSettingsIfAt(
                before.revertClock, trailingCommits = listOf(spawned), timestamp = Clock.System.now(),
            ) { null })
            wire.update(prompt.sid, """
                {"sessionUpdate":"tool_call_update","toolCallId":"spawn","status":"completed","rawOutput":{"agentId":2}}
            """.trimIndent())
            settling.await()
            host.storage.appendMessageCommit("Review the spawn result")
            assertEquals(before, host.currentFrontier())
            allowSettlement.complete(Unit)
            wire.update(prompt.sid, """{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"The reviewer is running."}}""")
            wire.answer(prompt, "Done")

            assertEquals(RequestFinish.Finish, running.await())
            val last = host.storage.latestIndex()
            val rows = host.storage.getCommitsIn(0..last, AgentCommitType.All)
            val toolRow = rows.single { it.commit is StableAcpToolCall }
            val tool = assertIs<StableAcpToolCall>(toolRow.commit)
            assertEquals("spawn", tool.toolCallId)
            assertEquals("completed", tool.status)
            assertTrue(toolRow.index > spawnIndex)
            val settlement = rows.filter { it.index == toolRow.index }.map { it.commit }
            assertEquals(emptyList(), settlement.filterIsInstance<UnstableSnapshot>().single().events)
            val cursor = assertIs<ContinuationCursor.Acp>(settlement.filterIsInstance<StableContinuation>().single().cursor)
            assertEquals(prompt.sid, cursor.externalSessionId)
            val commits = rows.map { it.commit }
            assertEquals(listOf(spawned), commits.filterIsInstance<StableSubagentCreatedEvent>())
            assertEquals(listOf(StableMessageCommit("Review the spawn result")), commits.filterIsInstance<StableMessageCommit>())
            val thought = commits.filterIsInstance<StableReasoning>().single().item.summary.single()
            assertEquals("The reviewer is running.", assertIs<ReasoningItemReasoningSummary.SummaryText>(thought).text)
            assertTrue(assistant("Done") in commits)
            assertTrue(commits.none { it is StableError })
            assertTrue(host.storage.getUnstableAtOrNull(last).orEmpty().isEmpty())
            assertTrue(wire.isOpen)

            val frontier = host.currentFrontier()
            val tail = assertNotNull(host.storage.patchSettingsIfAt(
                frontier.revertClock, trailingCommits = listOf(tailSpawn), timestamp = Clock.System.now(),
            ) { null })
            assertTrue(tail > frontier.mainTrackIndex)
            assertEquals(frontier, host.currentFrontier())
            compact(provider, host)
            val checkpoint = host.history().filterIsInstance<StableSummaryCompaction>().single()
            assertEquals(listOf(spawned, tailSpawn), checkpoint.retainedItems.filterIsInstance<StableSubagentCreatedEvent>())
            assertEquals(prompt.sid, host.externalId())
            assertTrue(wire.isOpen)
            assertEquals(1, wire.methods.count { it == "session/resume" })
        }
    }

    @Test
    fun inFlightRenamePlanAndConfigObservationMergeWithoutInterruptingThePrompt() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(openConfigValue = "default-model")
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            val patchingPlan = CompletableDeferred<Unit>()
            val allowPlan = CompletableDeferred<Unit>()
            host.beforeSettingsPatch = {
                patchingPlan.complete(Unit)
                allowPlan.await()
            }
            wire.update(prompt.sid, """{"sessionUpdate":"plan","entries":[{"content":"Review results","status":"in_progress"}]}""")
            patchingPlan.await()
            // The same settings field patch used by renameSession, without importing the RPC layer.
            val revertClock = host.storage.currentHead().revertClock
            host.storage.patchSettingsIfAt(revertClock, timestamp = Clock.System.now()) { it.copy(name = "Renamed by user") }
            wire.update(prompt.sid, """{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","currentValue":"remote-model","options":[]}]}""")
            allowPlan.complete(Unit)
            runCurrent()
            val inFlight = host.settings()
            assertEquals("Renamed by user", inFlight.name)
            val plan = host.history().filterIsInstance<StablePlanUpdate>().single()
            assertEquals(plan.arguments, inFlight.plan)
            val runner = assertIs<AgentRunnerSettings.Acp>(inFlight.runner)
            assertEquals("remote-model", runner.lastKnownConfigOptions.single().currentValue)
            assertTrue(runner.providerConfig.configOverrides.isEmpty())
            assertFalse(running.isCompleted)
            wire.answer(prompt, "Done")
            assertEquals(RequestFinish.Finish, running.await())
            assertEquals(inFlight, host.settings())
            assertTrue(assistant("Done") in host.history())
            assertTrue(host.history().none { it is StableError })
            assertTrue(wire.isOpen)
        }
    }

    @Test
    fun attachAndConfigNotificationPersistSessionObservationWithoutInventingOverrides() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(openConfigValue = "default-model")
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            assertEquals("default-model", assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions.single().currentValue)
            wire.update(prompt.sid, """{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","currentValue":"remote-model","options":[]}]}""")
            runCurrent()
            val settings = assertIs<AgentRunnerSettings.Acp>(host.settings().runner)
            assertEquals("remote-model", settings.lastKnownConfigOptions.single().currentValue)
            assertTrue(settings.providerConfig.configOverrides.isEmpty())
            val key = host.bridgeKey()
            assertEquals("remote-model", observeConfigOptions(key).first().single().currentValue)
            assertTrue(observeConfigOptions(key.copy(cwd = key.cwd.copy(path = "/wrong-binding"))).first().isEmpty())
            assertFalse(running.isCompleted)
            wire.answer(prompt, "Done")
            running.await()
            assertEquals(settings.lastKnownConfigOptions, assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions)
        }
    }

    @Test
    fun offlineRegistryShowsSavedOptionsWithoutAttachingOrWriting() = runTest {
        val host = seededHost("ext-live")
        val saved = AcpConfigOption(id = "model", name = "Model", currentValue = "saved")
        val settings = host.settings()
        host.storage.commit(listOf(settings.copy(
            runner = (settings.runner as AgentRunnerSettings.Acp).copy(lastKnownConfigOptions = listOf(saved)),
        )))
        withProvider(host, { error("Offline config must not attach") }, online = { false }) { _ ->
            val key = host.bridgeKey()
            val before = host.currentFrontier()
            assertEquals(listOf(saved), observeConfigOptions(key).first())
            assertEquals(before, host.currentFrontier())
        }
    }

    @Test
    fun emptySetConfigOptionReplyMarksOnlyThatOptionUnknownWithoutFabricatingAndForcesRealWriteBackToOld() = runTest {
        val host = seededHost("ext-live")
        val setCalls = mutableListOf<Pair<String, String>>()
        val wire = ProviderWire(
            openConfigOptionsJson = """
                {"configOptions":[
                  {"id":"model","currentValue":"old","options":[]},
                  {"id":"thought_level","currentValue":"high","options":[]}
                ]}
            """.trimIndent(),
            onSetConfigOption = { id, params ->
                val cfgId = params.getValue("configId").jsonPrimitive.content
                val value = params.getValue("value").jsonPrimitive.content
                setCalls += cfgId to value
                // Peer acknowledges with {} and sends zero config_option_update notifications.
                reply(id, buildJsonObject {})
            },
        )
        withProvider(host, { wire }) { provider ->
            val key = host.bridgeKey()
            val running = async { request(provider, host, host.accept(user("Attach"))) }
            val prompt = wire.prompts.receive()
            wire.answer(prompt, "Ready")
            assertEquals(RequestFinish.Finish, running.await())

            // Reconcile model=new, thought_level=high: thought_level skips (known == high), model sends and receives {} (succeeds).
            reconcileLiveConfigOptions(key, "ext-live", mapOf("model" to "new", "thought_level" to "high"))
            assertEquals(listOf("model" to "new"), setCalls)

            // Now revert back to model=old, thought_level=high:
            // model MUST issue a real RPC (its cache was marked unknown, not fabricated as "new" or left as "old"),
            // while thought_level STILL skips because its valid observation was preserved.
            reconcileLiveConfigOptions(key, "ext-live", mapOf("model" to "old", "thought_level" to "high"))
            assertEquals(listOf("model" to "new", "model" to "old"), setCalls)
        }
    }

    @Test
    fun persistedOverrideConflictOrRpcErrorRejectsWithZeroPromptWhileRuntimeOnlyDefaultWarnsAndContinues() = runTest {
        // 1) Persisted override RPC error fails attach with zero prompt sent.
        run {
            val base = acpSettings()
            val withOverride = base.copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "strict-target"))),
            )
            val host = TestHost(withOverride)
            val wire = ProviderWire(
                openConfigValue = "initial",
                onSetConfigOption = { id, _ -> fail(id, "Unsupported model value") },
            )
            withProvider(host, { wire }) { provider ->
                val failure = assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("Must not send prompt")))
                }
                assertIs<AcpRpcException>(failure.cause)
                assertTrue("model" in failure.message.orEmpty())
                assertTrue("persisted configOverrides" in failure.message.orEmpty())
                assertTrue("Unsupported model value" in failure.message.orEmpty())
                assertTrue(wire.prompts.tryReceive().isFailure, "Zero business prompt may be sent on persisted override RPC error")
            }
        }

        // 2) Persisted override fresh non-empty conflict fails attach with zero prompt sent.
        run {
            val base = acpSettings()
            val withOverride = base.copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "strict-target"))),
            )
            val host = TestHost(withOverride)
            val wire = ProviderWire(
                openConfigValue = "initial",
                onSetConfigOption = { id, _ ->
                    reply(
                        id,
                        io.github.stream29.kodex.acp.contract.AcpContractJson.parseToJsonElement(
                            """{"configOptions":[{"id":"model","currentValue":"other-model","options":[]}]}""",
                        ).let { it as kotlinx.serialization.json.JsonObject },
                    )
                },
            )
            withProvider(host, { wire }) { provider ->
                assertFailsWith<IllegalStateException> {
                    request(provider, host, host.accept(user("Must not send prompt on conflict")))
                }
                assertTrue(wire.prompts.tryReceive().isFailure, "Zero business prompt may be sent on fresh conflict")
            }
        }

        // 3) Runtime-only profile default (not in persisted configOverrides) allows warn-skip and sends prompt cleanly.
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[{"id":"thought_level","currentValue":"low","options":[]}]}""",
                onSetConfigOption = { id, _ -> fail(id, "Optional default unsupported") },
                onPrompt = { answer(it, "Continued cleanly") },
            )
            withProvider(host, { wire }, profileDefaults = mapOf("thought_level" to "ultra")) { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Run with optional default"))))
                assertEquals(listOf("Run with optional default"), wire.prompts.receive().texts)
            }
        }
    }

    @Test
    fun launchKeyChangeLeavesInFlightPromptIntactFiltersReadOnlyObservationClosesStaleReconcileAndSwitchesQueuedTurn() = runTest {
        val host = seededHost("ext-live")
        val initialPersisted = listOf(
            AcpConfigOption(id = "mode", name = "Mode", currentValue = "review"),
            AcpConfigOption(id = "model", name = "Model", currentValue = "persisted-m"),
        )
        host.storage.commit(listOf(host.settings().copy(
            runner = (host.settings().runner as AgentRunnerSettings.Acp).copy(lastKnownConfigOptions = initialPersisted),
        )))
        val opened = mutableListOf<Pair<String, List<String>>>()
        val wireA = ProviderWire(
            openConfigOptionsJson = """
                {"configOptions":[
                  {"id":"mode","currentValue":"review","options":[]},
                  {"id":"model","currentValue":"live-a","options":[]}
                ]}
            """.trimIndent(),
        )
        val wireB = ProviderWire(
            openConfigOptionsJson = """
                {"configOptions":[
                  {"id":"mode","currentValue":"review","options":[{"value":"accept-edits","name":"Accept Edits"}]},
                  {"id":"model","currentValue":"live-b","options":[{"value":"live-b","name":"Live B"}]}
                ]}
            """.trimIndent(),
        )
        val wires = ArrayDeque(listOf(wireA, wireB))
        lateinit var configService: AcpClientConfigService
        withProvider(
            host,
            wires::removeFirst,
            command = "codex",
            args = listOf("--v1"),
            onOpenTransport = { cmd, args -> opened += cmd to args },
            onServiceReady = { configService = it },
        ) { provider ->
            val key = host.bridgeKey()
            val liveObserved = mutableListOf<List<AcpConfigOption>>()
            val observerJob = launch { observeConfigOptions(key).collect { liveObserved += it } }
            try {
                val turn1 = async { request(provider, host, host.accept(user("Turn on A"))) }
                val prompt1 = wireA.prompts.receive()
                runCurrent()
                assertEquals(listOf("mode", "model"), liveObserved.last().map { it.id })
                assertEquals("live-a", liveObserved.last().single { it.id == "model" }.currentValue)

                // Edit launch key to agy while Turn 1 is still running on wireA.
                configService.upsertClientConfig("acp", "Agy", "env-1", "agy", listOf("acp", "--v2"), emptyMap())
                runCurrent()
                // In-flight Turn 1 is NOT interrupted or cancelled.
                assertTrue(wireA.cancellations.isEmpty())
                assertTrue(wireA.isOpen)
                assertFalse(turn1.isCompleted)

                // Active read-only observer reacts to streamCatalogNonce(), filters `mode` for agy without
                // rewriting Agent history or cache.
                assertEquals(listOf("model"), liveObserved.last().map { it.id })
                assertEquals("live-a", liveObserved.last().single().currentValue)
                assertEquals(listOf("model"), observeConfigOptions(key).first().map { it.id })
                assertTrue(configService.getClientConfig("acp")!!.cachedConfigOptions.isEmpty())
                assertEquals(listOf("mode", "model"), assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions.map { it.id })

                // Finish Turn 1 cleanly on A, then verify an idle old bridge's late unpersisted config update
                // is dropped by launch-key filtering and read-only observation falls back to persisted `live-a`.
                wireA.answer(prompt1, "Finished A")
                assertEquals(RequestFinish.Finish, turn1.await())
                wireA.update(
                    prompt1.sid,
                    """{"sessionUpdate":"config_option_update","configOptions":[{"id":"mode","currentValue":"review","options":[]},{"id":"model","currentValue":"late-idle-a","options":[]}]}""",
                )
                runCurrent()
                assertEquals(listOf("model"), liveObserved.last().map { it.id })
                assertEquals("live-a", liveObserved.last().single().currentValue)
                assertEquals("live-a", observeConfigOptions(key).first().single().currentValue)

                // Reconciling overrides against stale live attachment A closes A, sends zero set_config_option to A, and returns null.
                val beforeReconcile = host.currentFrontier()
                assertNull(reconcileLiveConfigOptions(key, "ext-live", mapOf("model" to "wanted")))
                assertFalse(wireA.isOpen)
                assertEquals(0, wireA.methods.count { it == "session/set_config_option" })
                assertEquals(1, opened.size)
                assertEquals(beforeReconcile, host.currentFrontier())

                // Next turn reads K_B inside promptMutex and opens wireB with new command & args.
                val turn2 = async { request(provider, host, host.accept(user("Turn on B"))) }
                val prompt2 = wireB.prompts.receive()
                assertEquals(listOf("codex" to listOf("--v1"), "agy" to listOf("acp", "--v2")), opened)
                assertEquals("ext-live", prompt2.sid)
                assertTrue("session/set_config_option" in wireB.methods)
                wireB.answer(prompt2, "Finished B")
                assertEquals(RequestFinish.Finish, turn2.await())
            } finally {
                observerJob.cancel()
            }
        }
    }

    @Test
    fun idleOldAttachmentExpiresAtVirtualIdleTtlAfterLaunchKeyChangeWithoutOpeningNewBridge() = runTest {
        val host = seededHost("ext-live")
        val wireA = ProviderWire(onPrompt = { answer(it, "Done A") })
        val opened = mutableListOf<Pair<String, List<String>>>()
        lateinit var configService: AcpClientConfigService
        withProvider(
            host,
            { wireA },
            command = "codex",
            args = listOf("--v1"),
            idleTtl = 60.seconds,
            onOpenTransport = { cmd, args -> opened += cmd to args },
            onServiceReady = { configService = it },
        ) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Initial"))))
            assertTrue(wireA.isOpen)
            configService.upsertClientConfig("acp", "Codex v2", "env-1", "codex", listOf("--v2"), emptyMap())
            runCurrent()
            // Saving does not forcibly terminate an idle attachment before TTL.
            assertTrue(wireA.isOpen)
            advanceTimeBy(60.seconds)
            runCurrent()
            assertFalse(wireA.isOpen)
            assertEquals(listOf("codex" to listOf("--v1")), opened)
        }
    }

    @Test
    fun agyEmptyCatalogRecoversOnceAcrossNewTtlResumeLoadAndModelWriteClear() = runTest {
        data class Scenario(
            val name: String,
            val mode: String, // "new", "ttl_resume", "load", "write_clear"
            val badConfigJson: String?,
            val overrides: Map<String, String> = emptyMap(),
        )

        val scenarios = listOf(
            Scenario("new-missing-field", "new", null),
            Scenario("ttl-resume-empty-array", "ttl_resume", """{"configOptions":[]}"""),
            Scenario(
                "load-missing-model",
                "load",
                """{"configOptions":[{"id":"thought_level","currentValue":"high","options":[{"value":"high","name":"High"}]}]}""",
            ),
            Scenario(
                "new-blank-and-null-choices",
                "new",
                """{"configOptions":[{"id":"model","currentValue":"","options":[{"value":""},{"value":"   "},{"value":null}]}]}""",
            ),
            Scenario(
                "resume-write-model-clears-catalog-and-rejects",
                "write_clear",
                agyCatalogJson(activeModel = "gemini-pro", models = listOf("gemini-pro", "gemini-4-neon")),
                overrides = mapOf("model" to "gemini-4-neon"),
            ),
        )

        for (scenario in scenarios) {
            val events = mutableListOf<String>()
            val base = acpSettings().let { s ->
                if (scenario.overrides.isEmpty()) s
                else s.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", scenario.overrides)))
            }
            val host = TestHost(base)
            if (scenario.mode != "new") {
                host.seedContinuation("ext-keep", lastDispatchedCommitIndex = 0)
            }
            val initialWarmWire = if (scenario.mode == "ttl_resume") {
                ProviderWire(
                    openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                    onPrompt = { answer(it, "Warm turn") },
                )
            } else {
                null
            }
            val badWire = ProviderWire(
                createdSessionId = "ext-bad",
                resumeUnsupportedFallbackToLoad = scenario.mode == "load",
                openConfigOptionsJson = scenario.badConfigJson,
                onClose = { events += "close:bad" },
                onSetConfigOption = if (scenario.mode == "write_clear") {
                    { id, _ ->
                        // Catalog becomes empty on wire AND RPC rejects with -32602 Unknown model ID.
                        update("ext-keep", """{"sessionUpdate":"config_option_update","configOptions":[]}""")
                        fail(id, "Unknown model ID: gemini-4-neon", code = -32602)
                    }
                } else {
                    null
                },
            )
            // Grouped options + duplicate + blank entries must deduplicate cleanly on recovery.
            val healthyGroupedJson = """
                {"configOptions":[
                  {"id":"mode","currentValue":"accept-edits","options":[{"value":"accept-edits","name":"Accept Edits"}]},
                  {"id":"model","currentValue":"${scenario.overrides["model"] ?: "gemini-pro"}","options":[
                    {"group":"Gemini","options":[
                      {"value":"gemini-pro","name":"Gemini Pro"},
                      {"value":"  ","name":"Blank"},
                      {"value":"gemini-pro","name":"Dup"},
                      {"value":"gemini-4-neon","name":"Gemini 4 Neon"}
                    ]}
                  ]}
                ]}
            """.trimIndent()
            val goodWire = ProviderWire(
                createdSessionId = "ext-good",
                resumeUnsupportedFallbackToLoad = scenario.mode == "load",
                openConfigOptionsJson = healthyGroupedJson,
                onPrompt = { answer(it, "Recovered:${scenario.name}") },
            )
            val wires = ArrayDeque(listOfNotNull(initialWarmWire, badWire, goodWire))
            var opensAfterWarm = 0
            lateinit var service: AcpClientConfigService
            withProvider(
                host,
                {
                    if (initialWarmWire == null || !initialWarmWire.isOpen) {
                        opensAfterWarm++
                        events += "open:$opensAfterWarm"
                    }
                    wires.removeFirst()
                },
                command = "/usr/local/bin/agy",
                args = listOf("acp"),
                idleTtl = 10.seconds,
                onServiceReady = { service = it },
            ) { provider ->
                if (scenario.mode == "ttl_resume") {
                    assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Warm"))))
                    assertTrue(initialWarmWire!!.isOpen)
                    advanceTimeBy(10.seconds)
                    runCurrent()
                    assertFalse(initialWarmWire.isOpen)
                }

                val turn = host.accept(user("Real input ${scenario.name}"))
                assertEquals(RequestFinish.Finish, request(provider, host, turn), scenario.name)

                // Bad bridge closed strictly BEFORE replacement bridge opened.
                assertEquals(listOf("open:1", "close:bad", "open:2"), events, scenario.name)
                assertFalse(badWire.isOpen, scenario.name)
                assertTrue(goodWire.isOpen, scenario.name)
                assertNotEquals(assertNotNull(badWire.invocationId), assertNotNull(goodWire.invocationId), scenario.name)
                assertFalse(hasLiveBridge(AgentId(1), badWire.invocationId!!, "env-1", 1L), scenario.name)
                assertTrue(hasLiveBridge(AgentId(1), goodWire.invocationId!!, "env-1", 1L), scenario.name)

                // Bad bridge sent zero prompts and zero session/close.
                assertTrue(badWire.prompts.tryReceive().isFailure, scenario.name)
                assertFalse("session/close" in badWire.methods, scenario.name)
                if (scenario.mode == "load") {
                    assertTrue("session/load" in badWire.methods && "session/load" in goodWire.methods, scenario.name)
                }

                val prompt = goodWire.prompts.receive()
                assertEquals(if (scenario.mode == "new") "ext-good" else "ext-keep", prompt.sid, scenario.name)
                assertEquals(listOf("Real input ${scenario.name}"), prompt.texts, scenario.name)
                assertTrue(goodWire.prompts.tryReceive().isFailure, scenario.name)
                assertTrue(host.history().none { it is StableError }, scenario.name)
                assertTrue(host.history().none { it is StableContinuationInvalid }, scenario.name)

                // Cached client catalog and session lastKnownConfigOptions hold healthy model catalog (no empty overwrite).
                val cached = assertNotNull(service.getClientConfig("acp")).cachedConfigOptions
                assertEquals(listOf("model"), cached.map { it.id }, scenario.name)
                assertEquals(
                    listOf("gemini-pro", "gemini-4-neon"),
                    cached.single().validChoiceValues(),
                    scenario.name,
                )
            }
        }
    }

    @Test
    fun agyEmptyCatalogExhaustion45sBudgetInnerRpcTimeoutAndExternalMissingSharedQuota() = runTest {
        // 1) Consecutive empty catalog: at most 1 extra bridge open, non-recoverable with both reasons, cursor preserved.
        run {
            val host = seededHost("ext-keep")
            val w1 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(openConfigOptionsJson = """{"configOptions":[{"id":"model","currentValue":"","options":[]}]}""")
            val wires = ArrayDeque(listOf(w1, w2))
            var opens = 0
            withProvider(
                host,
                {
                    opens++
                    wires.removeFirst()
                },
                command = "agy",
            ) { provider ->
                val thrown: Throwable = assertFailsWith<Exception> {
                    request(provider, host, host.accept(user("Must fail cleanly")))
                }
                assertFalse(thrown is RecoverableTurnInterruptionException)
                val failure = assertIs<AcpEmptyModelCatalogException>(thrown)
                assertEquals(2, opens)
                assertTrue("2 attempts" in failure.message.orEmpty(), failure.message)
                assertTrue("First failure:" in failure.message.orEmpty() && "Final failure:" in failure.message.orEmpty(), failure.message)
                assertFalse(w1.isOpen)
                assertFalse(w2.isOpen)
                assertTrue(w1.prompts.tryReceive().isFailure && w2.prompts.tryReceive().isFailure)
                assertTrue(w1.cancellations.isEmpty() && w2.cancellations.isEmpty())
                assertEquals("ext-keep", host.externalId(), "Empty catalog must not invalidate existing cursor")
                assertTrue(host.history().none { it is StableContinuationInvalid })
            }
        }

        // 2) Slow-but-healthy 12 s cold start is NOT artificially truncated to 5 s.
        run {
            val host = TestHost(acpSettings())
            val slowHealthy = ProviderWire(
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onOpenSession = { _, _, _, _ ->
                    delay(12.seconds)
                    false
                },
                onPrompt = { answer(it, "Healthy after 12s") },
            )
            withProvider(host, { slowHealthy }, command = "agy") { provider ->
                val running = async { request(provider, host, host.accept(user("Slow normal start"))) }
                advanceTimeBy(12.seconds)
                runCurrent()
                assertEquals(RequestFinish.Finish, running.await())
                assertEquals(listOf("Slow normal start"), slowHealthy.prompts.receive().texts)
            }
        }

        // 3) Attempt 1 takes 20 s (empty catalog), Attempt 2 blocks -> outer withTimeoutOrNull(25s) expires at total 45 s (NOT reset to +45 s).
        run {
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onOpenSession = { _, _, _, _ ->
                    delay(20.seconds)
                    false
                },
            )
            val w2 = ProviderWire(
                onOpenSession = { _, _, _, _ -> true }, // Never replies
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                val running = async {
                    val thrown: Throwable = assertFailsWith<Exception> {
                        request(provider, host, host.accept(user("Budget test")))
                    }
                    assertFalse(thrown is RecoverableTurnInterruptionException)
                    assertIs<AcpColdAttachTimeoutException>(thrown)
                }
                advanceTimeBy(44.seconds)
                runCurrent()
                assertFalse(running.isCompleted)
                advanceTimeBy(1.seconds)
                runCurrent()
                val timeout = running.await()
                assertEquals(2, timeout.attempts)
                assertEquals(45_000L, timeout.elapsedMs)
                assertTrue("session_new" in timeout.message.orEmpty(), timeout.message)
                assertTrue("Prior attempt failure:" in timeout.message.orEmpty(), timeout.message)
                assertTrue(timeout.suppressedExceptions.any { it is AcpEmptyModelCatalogException })
                assertFalse(w1.isOpen)
                assertFalse(w2.isOpen)
                assertTrue(w2.prompts.tryReceive().isFailure)
            }
        }

        // 4) First-attempt inner 30 s RPC timeout while online converts to non-recoverable timeout WITHOUT retrying.
        run {
            val host = TestHost(acpSettings())
            val hung = ProviderWire(onOpenSession = { _, _, _, _ -> true })
            var opens = 0
            withProvider(
                host,
                {
                    opens++
                    hung
                },
                command = "agy",
            ) { provider ->
                val running = async {
                    val thrown: Throwable = assertFailsWith<Exception> {
                        request(provider, host, host.accept(user("Inner RPC timeout")))
                    }
                    assertFalse(thrown is RecoverableTurnInterruptionException)
                    assertIs<AcpColdAttachTimeoutException>(thrown)
                }
                advanceTimeBy(30.seconds)
                runCurrent()
                running.await()
                assertEquals(1, opens, "Online inner RPC timeout must not retry")
                assertFalse(hung.isOpen)
                assertTrue(hung.prompts.tryReceive().isFailure)
            }
        }

        // 5a) ExternalMissing shares the single empty-catalog retry quota:
        // resume(empty) -> resume(ExternalMissing) -> new(empty) MUST stop immediately (zero 4th open).
        run {
            val host = seededHost("ext-missing")
            val w1 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(resumeMissing = true)
            val w3 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val wires = ArrayDeque(listOf(w1, w2, w3))
            var opens = 0
            withProvider(
                host,
                {
                    opens++
                    wires.removeFirst()
                },
                command = "agy",
            ) { provider ->
                val failure = assertFailsWith<AcpEmptyModelCatalogException> {
                    request(provider, host, host.accept(user("Shared quota")))
                }
                assertEquals(3, opens)
                assertNull(host.externalId(), "Real ExternalMissing invalidates old cursor")
                assertEquals(
                    listOf(StableContinuationInvalid("external_session_missing")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
                assertTrue(failure.suppressedExceptions.any { it is AcpRpcException })
                assertFalse(w1.isOpen || w2.isOpen || w3.isOpen)
            }
        }

        // 5b) ExternalMissing shares the 45 s monotonic deadline (never resets on fallback to newSession).
        run {
            val host = seededHost("ext-missing")
            val w1 = ProviderWire(
                resumeMissing = true,
                onOpenSession = { method, _, _, _ ->
                    if (method == "session/resume") delay(20.seconds)
                    false
                },
            )
            val w2 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onOpenSession = { _, _, _, _ ->
                    delay(15.seconds)
                    false
                },
            )
            val w3 = ProviderWire(onOpenSession = { _, _, _, _ -> true })
            val wires = ArrayDeque(listOf(w1, w2, w3))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                val running = async {
                    assertFailsWith<AcpColdAttachTimeoutException> {
                        request(provider, host, host.accept(user("Shared deadline")))
                    }
                }
                advanceTimeBy(44.seconds)
                runCurrent()
                assertFalse(running.isCompleted)
                advanceTimeBy(1.seconds)
                runCurrent()
                val timeout = running.await()
                assertEquals(3, timeout.attempts)
                assertEquals(45_000L, timeout.elapsedMs)
                assertFalse(w3.isOpen)
            }
        }
    }

    @Test
    fun agyNonEmptyCatalogConfigRejectionsOrderingRuntimeDefaultsModeAndRedaction() = runTest {
        val healthyWithThoughts = agyCatalogJson(
            activeModel = "gemini-pro",
            models = listOf("gemini-pro", "gemini-4-neon"),
            thoughtLevel = "low",
            thoughtChoices = listOf("low", "high"),
        )

        // 1) Invalid & blank persisted model on new and resume reject immediately with zero set_config_option, zero retry, zero prompt.
        for (isResume in listOf(false, true)) {
            for (badModel in listOf("unknown-model", "   ")) {
                val base = acpSettings().copy(
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to badModel))),
                )
                val host = TestHost(base)
                if (isResume) host.seedContinuation("ext-keep")
                val wire = ProviderWire(openConfigOptionsJson = healthyWithThoughts)
                var opens = 0
                withProvider(host, { opens++; wire }, command = "agy") { provider ->
                    val err = assertFailsWith<AcpConfigOptionRejectedException> {
                        request(provider, host, host.accept(user("Bad model")))
                    }
                    assertEquals(1, opens)
                    assertFalse("session/set_config_option" in wire.methods)
                    assertTrue(wire.prompts.tryReceive().isFailure)
                    assertTrue("persisted configOverrides" in err.message.orEmpty(), err.message)
                    assertTrue("gemini-pro" in err.message.orEmpty() && "gemini-4-neon" in err.message.orEmpty(), err.message)
                }
            }
        }

        // 2) Valid model ID rejected by -32602 RPC WITHOUT empty catalog does NOT retry; credentials & NUL are redacted.
        run {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "gemini-4-neon"))),
            )
            val host = TestHost(base)
            val wire = ProviderWire(
                openConfigOptionsJson = healthyWithThoughts,
                onSetConfigOption = { id, _ ->
                    fail(
                        id,
                        "Unknown model ID\u0000: Authorization: Bearer sk-secret-token-xyz api_key=supersecret999 is offline not found",
                        data = JsonPrimitive("refresh_token=nested-secret-777"),
                        code = -32602,
                    )
                },
            )
            var opens = 0
            withProvider(
                host,
                { opens++; wire },
                command = "agy",
                args = listOf("acp", "--secret-arg-do-not-leak"),
            ) { provider ->
                val thrown: Throwable = assertFailsWith<Exception> {
                    request(provider, host, host.accept(user("Secret test")))
                }
                assertFalse(thrown is RecoverableTurnInterruptionException)
                val err = assertIs<AcpConfigOptionRejectedException>(thrown)
                assertEquals(1, opens, "Non-empty catalog RPC -32602 must NOT retry")
                assertFalse(AcpBridgeHandle.isDisconnectError(err))
                assertTrue(wire.prompts.tryReceive().isFailure)
                val rendered = listOfNotNull(err.message, err.cause?.message, formatMcpDiagnostic(err)).joinToString("\n")
                assertTrue("-32602" in rendered, rendered)
                assertTrue("<redacted>" in rendered, rendered)
                assertFalse("sk-secret-token-xyz" in rendered, rendered)
                assertFalse("supersecret999" in rendered, rendered)
                assertFalse("nested-secret-777" in rendered, rendered)
                assertFalse("--secret-arg-do-not-leak" in rendered, rendered)
                assertFalse('\u0000' in rendered, rendered)
            }
        }

        // 3) thought_level RPC rejection and fresh/notification conflict fail immediately with zero prompt and zero retry.
        for (conflictViaNotification in listOf(false, true)) {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "gemini-pro", "thought_level" to "high"))),
            )
            val host = TestHost(base)
            val wire = ProviderWire(
                openConfigOptionsJson = healthyWithThoughts,
                onSetConfigOption = { id, _ ->
                    val conflictPayload = AcpContractJson.parseToJsonElement(
                        agyCatalogJson(activeModel = "gemini-pro", thoughtLevel = "low", thoughtChoices = listOf("low", "high")),
                    ).jsonObject
                    if (conflictViaNotification) {
                        val updateObj = buildJsonObject {
                            put("sessionUpdate", "config_option_update")
                            put("configOptions", conflictPayload.getValue("configOptions"))
                        }
                        update("ext-created", updateObj.toString())
                        reply(id, buildJsonObject {})
                    } else {
                        reply(id, conflictPayload)
                    }
                },
            )
            withProvider(host, { wire }, command = "agy") { provider ->
                val err = assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("Conflict")))
                }
                assertTrue("thought_level" in err.message.orEmpty(), err.message)
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }

        // 4) agy mode overrides persisted "mode"="plan" to "accept-edits" and warns-continues when peer rejects mode.
        run {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("mode" to "plan"))),
            )
            val host = TestHost(base)
            val setCalls = mutableListOf<Pair<String, String>>()
            val wire = ProviderWire(
                openConfigOptionsJson = agyCatalogJson(activeModel = "gemini-pro", mode = "review"),
                onSetConfigOption = { id, params ->
                    val cfgId = params.getValue("configId").jsonPrimitive.content
                    val value = params.getValue("value").jsonPrimitive.content
                    setCalls += cfgId to value
                    fail(id, "mode unsupported", code = -32602)
                },
                onPrompt = { answer(it, "Mode ignored cleanly") },
            )
            withProvider(host, { wire }, command = "agy") { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Run"))))
                assertEquals(listOf("mode" to "accept-edits"), setCalls)
                assertEquals(listOf("Run"), wire.prompts.receive().texts)
            }
        }

        // 5) Persisted override with identical key/value to profile default is still treated as PersistedOverride (must fail!).
        run {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("thought_level" to "ultra"))),
            )
            val host = TestHost(base)
            val wire = ProviderWire(openConfigOptionsJson = healthyWithThoughts)
            withProvider(
                host,
                { wire },
                command = "agy",
                profileDefaults = mapOf("thought_level" to "ultra"),
            ) { provider ->
                val err = assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("Same value in overrides and defaults")))
                }
                assertTrue("persisted configOverrides" in err.message.orEmpty(), err.message)
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }

        // 6) Order independence: thought_level passed BEFORE model still sets model first; already-matched model is skipped.
        run {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(
                    AgentProviderConfig.Acp(
                        "acp",
                        linkedMapOf("thought_level" to "high", "model" to "gemini-4-neon"),
                    ),
                ),
            )
            val host = TestHost(base)
            val setCalls = mutableListOf<Pair<String, String>>()
            var currentModel = "gemini-pro"
            var currentThought = "low"
            val wire = ProviderWire(
                openConfigOptionsJson = healthyWithThoughts,
                onSetConfigOption = { id, params ->
                    val cfgId = params.getValue("configId").jsonPrimitive.content
                    val value = params.getValue("value").jsonPrimitive.content
                    setCalls += cfgId to value
                    if (cfgId == "model") currentModel = value
                    if (cfgId == "thought_level") currentThought = value
                    reply(
                        id,
                        AcpContractJson.parseToJsonElement(
                            agyCatalogJson(
                                activeModel = currentModel,
                                models = listOf("gemini-pro", "gemini-4-neon"),
                                thoughtLevel = currentThought,
                                thoughtChoices = listOf("low", "high"),
                            ),
                        ).jsonObject,
                    )
                },
                onPrompt = { answer(it, "Ordered ok") },
            )
            withProvider(host, { wire }, command = "agy") { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("First"))))
                assertEquals(listOf("model" to "gemini-4-neon", "thought_level" to "high"), setCalls)
                // Already-matched model must be skipped while changed thought_level still writes.
                val updatedSettings = host.settings().copy(
                    runner = AgentRunnerSettings.Acp(
                        AgentProviderConfig.Acp(
                            "acp",
                            linkedMapOf("thought_level" to "low", "model" to "gemini-4-neon"),
                        ),
                    ),
                )
                host.storage.commit(listOf(updatedSettings))
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Second"))))
                assertEquals(
                    listOf("model" to "gemini-4-neon", "thought_level" to "high", "thought_level" to "low"),
                    setCalls,
                )
            }
        }

        // 7) Runtime-only stale default model MUST fail asking to update default model; runtime-only non-model default warns and continues.
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(openConfigOptionsJson = healthyWithThoughts)
            withProvider(host, { wire }, command = "agy", profileDefaults = mapOf("model" to "stale-default")) { provider ->
                val err = assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("Stale default model")))
                }
                assertTrue("runtime clientConfig.defaults" in err.message.orEmpty(), err.message)
                assertTrue("update the client default model" in err.message.orEmpty(), err.message)
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                openConfigOptionsJson = healthyWithThoughts,
                onPrompt = { answer(it, "Default thought skipped") },
            )
            withProvider(host, { wire }, command = "agy", profileDefaults = mapOf("thought_level" to "stale-thought")) { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Non-critical default"))))
                assertEquals(listOf("Non-critical default"), wire.prompts.receive().texts)
            }
        }
    }

    @Test
    fun agyActiveModelGatesNoTargetEmptyEchoLateClearReusedRecoveryAndNonAgyContrast() = runTest {
        val unactivatedAgy = agyCatalogJson(activeModel = "", models = listOf("gemini-pro", "gemini-4-neon"))
        val healthyAgy = agyCatalogJson(activeModel = "gemini-pro", models = listOf("gemini-pro", "gemini-4-neon"), thoughtLevel = "low", thoughtChoices = listOf("low", "high"))

        // 1) No target model + unactivated currentValue fails directly without retrying.
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(openConfigOptionsJson = unactivatedAgy)
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                val err = assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("No active model")))
                }
                assertEquals(1, opens)
                assertTrue("explicitly select a model" in err.message.orEmpty(), err.message)
                assertTrue("gemini-pro" in err.message.orEmpty(), err.message)
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }

        // 2) agy set_config_option("model", ...) returning {} with zero updates does NOT retry as empty catalog,
        // and refuses to send because active model is unconfirmed.
        run {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "gemini-4-neon"))),
            )
            val host = TestHost(base)
            val wire = ProviderWire(
                openConfigOptionsJson = healthyAgy,
                onSetConfigOption = { id, _ -> reply(id, buildJsonObject {}) },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                val err = assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("No echo on model")))
                }
                assertEquals(1, opens, "{} no-echo must not be misclassified as empty catalog")
                assertTrue("unconfirmed" in err.message.orEmpty(), err.message)
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }

        // 3) Live reconcile on agy: {} reply on model forces real write back to old while keeping thought_level skipped;
        // invalid target fails without opening bridge.
        run {
            val host = seededHost("ext-live")
            val setCalls = mutableListOf<Pair<String, String>>()
            val wire = ProviderWire(
                openConfigOptionsJson = healthyAgy,
                onSetConfigOption = { id, params ->
                    val cfgId = params.getValue("configId").jsonPrimitive.content
                    val value = params.getValue("value").jsonPrimitive.content
                    setCalls += cfgId to value
                    reply(id, buildJsonObject {})
                },
                onPrompt = { answer(it, "Ready") },
            )
            withProvider(host, { wire }, command = "agy") { provider ->
                val key = host.bridgeKey()
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Attach"))))
                assertFailsWith<AcpConfigOptionRejectedException> {
                    reconcileLiveConfigOptions(key, "ext-live", mapOf("model" to "not-in-catalog"))
                }
                assertTrue(setCalls.isEmpty())
                reconcileLiveConfigOptions(key, "ext-live", mapOf("model" to "gemini-4-neon", "thought_level" to "low"))
                assertEquals(listOf("model" to "gemini-4-neon"), setCalls)
                reconcileLiveConfigOptions(key, "ext-live", mapOf("model" to "gemini-pro", "thought_level" to "low"))
                assertEquals(listOf("model" to "gemini-4-neon", "model" to "gemini-pro"), setCalls)
            }
        }

        // 4) Late config_option_update clears model AFTER PG pre-commit -> rolls back continuation, closes Created, zero prompt, no retry.
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(createdSessionId = "ext-late-clear", openConfigOptionsJson = healthyAgy)
            var cleared = false
            host.afterAppend = { commits, _ ->
                if (!cleared && commits.any { it is StableContinuation }) {
                    cleared = true
                    wire.update("ext-late-clear", """{"sessionUpdate":"config_option_update","configOptions":[]}""")
                    runCurrent()
                }
            }
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("Must roll back")))
                }
                assertEquals(1, opens)
                assertTrue(wire.prompts.tryReceive().isFailure)
                assertFalse(wire.isOpen)
                assertNull(host.externalId())
                assertEquals(
                    listOf(StableContinuationInvalid("prompt_not_attempted")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
            }
        }

        // 5) Stale reused agy attachment whose catalog was emptied while idle closes by identity and recovers on same s.
        run {
            val host = seededHost("ext-reuse")
            val w1 = ProviderWire(
                openConfigOptionsJson = healthyAgy,
                onPrompt = { answer(it, "First ok") },
            )
            val w2 = ProviderWire(
                openConfigOptionsJson = healthyAgy,
                onPrompt = { answer(it, "Second recovered") },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Turn 1"))))
                assertTrue(w1.isOpen)
                w1.update("ext-reuse", """{"sessionUpdate":"config_option_update","configOptions":[]}""")
                runCurrent()
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Turn 2"))))
                assertFalse(w1.isOpen)
                assertTrue(w2.isOpen)
                val secondPrompt = w2.prompts.receive()
                assertEquals("ext-reuse", secondPrompt.sid)
                assertEquals(listOf("Turn 2"), secondPrompt.texts)
            }
        }

        // 6) Non-agy contrast: absent configOptions, {} no-echo on model, and stale runtime-only default model ALL succeed.
        run {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "custom-model"))),
            )
            val host = TestHost(base)
            val wire = ProviderWire(
                openConfigOptionsJson = null,
                onSetConfigOption = { id, params ->
                    if (params.getValue("configId").jsonPrimitive.content == "model") {
                        reply(id, buildJsonObject {})
                    } else {
                        fail(id, "Unsupported default")
                    }
                },
                onPrompt = { answer(it, "Non-agy ok") },
            )
            withProvider(
                host,
                { wire },
                command = "test-acp",
                profileDefaults = mapOf("thought_level" to "unsupported"),
            ) { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Non-agy request"))))
                assertEquals(listOf("Non-agy request"), wire.prompts.receive().texts)
            }
        }
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onSetConfigOption = { id, _ -> fail(id, "Stale non-agy default model unsupported") },
                onPrompt = { answer(it, "Non-agy stale default model ok") },
            )
            withProvider(
                host,
                { wire },
                command = "test-acp",
                profileDefaults = mapOf("model" to "stale-non-agy-model"),
            ) { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Non-agy default model"))))
                assertEquals(listOf("Non-agy default model"), wire.prompts.receive().texts)
            }
        }
    }

    @Test
    fun agySessionNewInternalErrorRecoversOnceWith100msBackoffAcrossArgsCwdReconfigureExternalMissingAndAppendFallback() = runTest {
        // 1) Normal args cold start + data == null -> close bad bridge, backoff 100 ms, reopen once, succeed cleanly.
        run {
            val host = TestHost(acpSettings())
            val pendingAsk = host.createAskUser(testAskQuestion, AskUserDeliveryMode.SteerTurn)
            val events = mutableListOf<Pair<Long, String>>()
            val openedArgs = mutableListOf<Pair<String, List<String>>>()
            val normalArgs = listOf("acp", "--dangerously-skip-permissions")
            val w1 = ProviderWire(
                createdSessionId = "ext-bad-1",
                onClose = { events += testScheduler.currentTime to "close:1" },
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val w2 = ProviderWire(
                createdSessionId = "ext-good-1",
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { answer(it, "Recovered normal args") },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            var opens = 0
            withProvider(
                host,
                {
                    opens++
                    events += testScheduler.currentTime to "open:$opens"
                    wires.removeFirst()
                },
                command = "agy",
                args = normalArgs,
                onOpenTransport = { cmd, args -> openedArgs += cmd to args },
            ) { provider ->
                val running = async { request(provider, host, host.accept(user("Cold normal args"))) }
                runCurrent()
                assertEquals(1, opens, "Must wait 100 ms backoff before opening replacement bridge")
                assertFalse(w1.isOpen, "Bad bridge must close before 100 ms backoff")
                advanceTimeBy(99.milliseconds)
                runCurrent()
                assertEquals(1, opens, "Replacement bridge must not open before 100 ms")
                advanceTimeBy(1.milliseconds)
                runCurrent()
                assertEquals(RequestFinish.Finish, running.await())

                assertEquals(listOf("agy" to normalArgs, "agy" to normalArgs), openedArgs)
                assertEquals(listOf(0L to "open:1", 0L to "close:1", 100L to "open:2"), events)
                assertEquals(listOf("initialize", "session/new"), w1.methods)
                assertEquals(listOf("initialize", "session/new", "session/prompt"), w2.methods)
                assertNotEquals(assertNotNull(w1.invocationId), assertNotNull(w2.invocationId))
                assertFalse(hasLiveBridge(AgentId(1), w1.invocationId!!, "env-1", 1L))
                assertTrue(hasLiveBridge(AgentId(1), w2.invocationId!!, "env-1", 1L))
                assertTrue(w1.prompts.tryReceive().isFailure)
                val prompt = w2.prompts.receive()
                assertEquals("ext-good-1", prompt.sid)
                assertEquals(listOf("Cold normal args"), prompt.texts)
                assertTrue(host.history().none { it is StableError })
                val continuations = host.history().filterIsInstance<StableContinuation>()
                assertEquals(2, continuations.size)
                assertTrue(continuations.all { (it.cursor as? ContinuationCursor.Acp)?.externalSessionId == "ext-good-1" })
                assertTrue(host.publishedAskCleanupHeads.isEmpty())
                assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single { it.askId == pendingAsk.askId }.isPending)
            }
        }

        // 2) --process-per-session args + cwd switch (ExecutionReconfigured) + data == JsonNull +
        // immediate peer EOF right after sending -32603 (simulating agy front retiring worker 1).
        run {
            val baseTime = testScheduler.currentTime
            val host = TestHost(acpSettings())
            host.accept(user("Prior work in /repo"))
            host.storage.commit(listOf(assistant("Done in /repo")))
            host.seedContinuation("ext-old-cwd", lastDispatchedCommitIndex = 1)
            val newCwdSettings = host.settings().copy(cwd = AgentCwd("env-1", "/repo/DeviceManagement"))
            host.storage.commit(listOf(newCwdSettings, StableContinuationInvalid("switch_llm")))

            val ppsArgs = listOf("acp", "--process-per-session", "--dangerously-skip-permissions")
            val openedArgs = mutableListOf<Pair<String, List<String>>>()
            val openTimes = mutableListOf<Long>()
            val w1 = ProviderWire(
                createdSessionId = "ext-bad-eof",
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, data = JsonNull, code = -32603)
                        // Peer closes transport / EOFs immediately after writing the JSON-RPC error frame.
                        finishIncoming()
                        yield()
                        yield()
                        true
                    } else {
                        false
                    }
                },
            )
            val w2 = ProviderWire(
                createdSessionId = "ext-new-cwd",
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { answer(it, "Recovered after cwd switch and immediate EOF") },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(
                host,
                {
                    openTimes += testScheduler.currentTime - baseTime
                    wires.removeFirst()
                },
                command = "agy",
                args = ppsArgs,
                onOpenTransport = { cmd, args -> openedArgs += cmd to args },
            ) { provider ->
                val turn = host.accept(user("Continue in DeviceManagement"))
                    .copy(resumeReason = ResumeReason.ExecutionReconfigured)
                val running = async { request(provider, host, turn) }
                advanceTimeBy(100.milliseconds)
                runCurrent()
                assertEquals(RequestFinish.Finish, running.await())

                assertEquals(listOf("agy" to ppsArgs, "agy" to ppsArgs), openedArgs)
                assertEquals(listOf(0L, 100L), openTimes)
                assertFalse(w1.isOpen)
                assertTrue(w2.isOpen)
                assertEquals("/repo/DeviceManagement", w2.newSessionParams.single()["cwd"]?.jsonPrimitive?.content)
                val prompt = w2.prompts.receive()
                assertEquals("ext-new-cwd", prompt.sid)
                assertTrue(prompt.texts.any { "kodex agent sql --stdin" in it }, prompt.texts.toString())
                assertTrue(prompt.texts.any { AcpLlmProvider.continuationPrompt(ResumeReason.ExecutionReconfigured) == it }, prompt.texts.toString())
                assertTrue(prompt.texts.any { it == "Continue in DeviceManagement" }, prompt.texts.toString())
                assertTrue(host.history().none { it is StableError })
                assertEquals(1, host.history().count { it is StableContinuationInvalid && it.reason == "switch_llm" })
            }
        }

        // 3) resume/load -> ExternalMissing -> new with injectKodexSystemPrompt + supportsAppend:
        // Attempt 1 session/new rejects append (-32602), falls back without append and hits -32603 ->
        // backoff 100 ms -> Attempt 2 succeeds with systemPromptAppendApplied=true (history instruction via append, not duplicated in prompt).
        run {
            val host = TestHost(acpSettings())
            host.accept(user("Historical context"))
            host.storage.commit(listOf(assistant("Historical reply")))
            host.seedContinuation("ext-stale-missing", lastDispatchedCommitIndex = 1)

            val wResumeMissing = ProviderWire(
                resumeUnsupportedFallbackToLoad = true,
                resumeMissing = true,
            )
            var firstNewAttempts = 0
            val wNewBadAfterAppendFallback = ProviderWire(
                createdSessionId = "ext-bad-append",
                supportsAppend = true,
                onOpenSession = { method, id, _, params ->
                    if (method == "session/new") {
                        firstNewAttempts++
                        if (firstNewAttempts == 1) {
                            assertNotNull(params["systemPrompt"], "First session/new must carry systemPrompt append")
                            fail(id, "Invalid params: systemPrompt rejected", code = -32602)
                        } else {
                            assertNull(params["systemPrompt"], "Fallback session/new must omit systemPrompt")
                            fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        }
                        true
                    } else {
                        false
                    }
                },
            )
            val wNewRecovered = ProviderWire(
                createdSessionId = "ext-recovered-missing",
                supportsAppend = true,
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { answer(it, "Rebuilt after missing and -32603") },
            )
            val wires = ArrayDeque(listOf(wResumeMissing, wNewBadAfterAppendFallback, wNewRecovered))
            var opens = 0
            withProvider(
                host,
                {
                    opens++
                    wires.removeFirst()
                },
                command = "agy",
                args = listOf("acp", "--process-per-session"),
                injectKodexSystemPrompt = true,
            ) { provider ->
                val running = async { request(provider, host, host.accept(user("After missing"))) }
                advanceTimeBy(100.milliseconds)
                runCurrent()
                assertEquals(RequestFinish.Finish, running.await())

                assertEquals(3, opens, "1 resume/load + 2 session/new (1 extra open)")
                assertEquals(listOf("initialize", "session/resume", "session/load"), wResumeMissing.methods)
                assertEquals(listOf("initialize", "session/new", "session/new"), wNewBadAfterAppendFallback.methods)
                assertEquals(listOf("initialize", "session/new", "session/prompt"), wNewRecovered.methods)
                assertEquals(
                    listOf(StableContinuationInvalid("external_session_missing")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
                assertNotNull(wNewRecovered.newSessionParams.single()["systemPrompt"])
                val prompt = wNewRecovered.prompts.receive()
                assertEquals("ext-recovered-missing", prompt.sid)
                assertEquals(
                    listOf(
                        renderAcpRuntimeStateDelta(
                            AgentContextPrefix(cwd = "/repo", requestUserInputMode = RequestUserInputMode.AskUser, agentPath = listOf(1)),
                        ),
                        "After missing",
                    ),
                    prompt.texts,
                    "History instruction was carried via systemPrompt append and runtime state delta precedes the first prompt",
                )
                assertTrue(host.history().none { it is StableError })
                assertFalse(wResumeMissing.isOpen || wNewBadAfterAppendFallback.isOpen)
                assertTrue(wNewRecovered.isOpen)
            }
        }
    }

    @Test
    fun agySessionNewInternalErrorExhaustionImmediateEof45sBudgetUnder100msRemainingAndRedaction() = runTest {
        // 1) Two consecutive -32603 errors (both followed by immediate EOF, first after -32602 append fallback,
        // second with transport close failure) exhaust cleanly as ordinary non-recoverable failure with full diagnostics.
        run {
            val host = TestHost(acpSettings())
            val pendingAsk = host.createAskUser(testAskQuestion, AskUserDeliveryMode.SteerTurn)
            var w1NewCalls = 0
            val w1 = ProviderWire(
                supportsAppend = true,
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        w1NewCalls++
                        if (w1NewCalls == 1) {
                            fail(id, "Invalid params: Bearer sk-secret-append-111\u0000", code = -32602)
                        } else {
                            fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                            finishIncoming()
                            yield()
                            yield()
                        }
                        true
                    } else {
                        false
                    }
                },
            )
            val w2 = ProviderWire(
                supportsAppend = true,
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, data = JsonNull, code = -32603)
                        finishIncoming()
                        yield()
                        yield()
                        true
                    } else {
                        false
                    }
                },
                failClose = { IllegalStateException("close-cleanup-secret api_key=leak999\u0000") },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            var opens = 0
            withProvider(
                host,
                {
                    opens++
                    wires.removeFirst()
                },
                command = "agy",
                args = listOf("acp", "--process-per-session"),
                injectKodexSystemPrompt = true,
            ) { provider ->
                val running = async {
                    val thrown: Throwable = assertFailsWith<Exception> {
                        request(provider, host, host.accept(user("Double -32603")))
                    }
                    assertFalse(thrown is CancellationException)
                    assertFalse(thrown is RecoverableTurnInterruptionException)
                    assertFalse(AcpBridgeHandle.isDisconnectError(thrown))
                    assertIs<AcpSessionNewRejectedException>(thrown)
                }
                advanceTimeBy(100.milliseconds)
                runCurrent()
                val failure = running.await()
                assertEquals(2, opens)
                assertFalse(w1.isOpen || w2.isOpen)
                assertTrue(w1.prompts.tryReceive().isFailure && w2.prompts.tryReceive().isFailure)
                assertTrue(w1.cancellations.isEmpty() && w2.cancellations.isEmpty())
                assertTrue(host.publishedAskCleanupHeads.isEmpty(), "Online exhaustion must NOT cancel pending Ask")
                assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single { it.askId == pendingAsk.askId }.isPending)

                val topMessage = failure.message.orEmpty()
                assertTrue("acp" in topMessage && "env-1" in topMessage, topMessage)
                assertTrue("session_new" in topMessage && "2 attempts" in topMessage, topMessage)
                assertTrue("First failure:" in topMessage && "Final failure:" in topMessage, topMessage)
                assertTrue("-32603" in topMessage && AgySessionNewInternalErrorMessage in topMessage, topMessage)
                assertFalse('\u0000' in topMessage, topMessage)
                assertFalse("sk-secret-append-111" in topMessage, topMessage)
                assertFalse("leak999" in topMessage, topMessage)

                val finalCause = assertIs<AcpSessionNewRejectedException>(failure.cause)
                assertEquals("-32603", finalCause.rpcCause.code)
                assertTrue(finalCause.suppressedExceptions.any { "close-cleanup-secret" in it.message.orEmpty() })
                val firstSuppressed = assertIs<AcpSessionNewRejectedException>(
                    failure.suppressedExceptions.first { it is AcpSessionNewRejectedException },
                )
                assertTrue(firstSuppressed.rpcCause.suppressedExceptions.any { it is AcpRpcException && it.code == "-32602" })
            }
        }

        // 2) Attempt 1 takes 20 s -> -32603 -> 100 ms backoff -> Attempt 2 hangs -> total budget expires at 45 s (not reset).
        run {
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        delay(20.seconds)
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val w2 = ProviderWire(
                onOpenSession = { method, _, _, _ -> method == "session/new" }, // Hang forever
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                val running = async {
                    val thrown: Throwable = assertFailsWith<Exception> {
                        request(provider, host, host.accept(user("Second hangs until 45s")))
                    }
                    assertFalse(thrown is RecoverableTurnInterruptionException)
                    assertIs<AcpColdAttachTimeoutException>(thrown)
                }
                advanceTimeBy(44_999.milliseconds)
                runCurrent()
                assertFalse(running.isCompleted)
                advanceTimeBy(1.milliseconds)
                runCurrent()
                val timeout = running.await()
                assertEquals(2, timeout.attempts)
                assertEquals(45_000L, timeout.elapsedMs)
                assertTrue("session_new" in timeout.message.orEmpty(), timeout.message)
                assertTrue("Prior attempt failure:" in timeout.message.orEmpty(), timeout.message)
                assertTrue(timeout.suppressedExceptions.any { it is AcpSessionNewRejectedException })
                assertFalse(w1.isOpen || w2.isOpen)
                assertTrue(w2.prompts.tryReceive().isFailure)
            }
        }

        // 3) Remaining budget <= 100 ms after Attempt 1 (both exact 100 ms and 50 ms remaining):
        // MUST NOT delay 100 ms, MUST NOT open 2nd bridge, exhausts directly as ordinary timeout with -32603 cause.
        for (attempt1DurationMs in listOf(44_900L, 44_950L)) {
            val host = TestHost(acpSettings())
            val pendingAsk = host.createAskUser(testAskQuestion, AskUserDeliveryMode.SteerTurn)
            val startTime = testScheduler.currentTime
            val w1 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        // Split across openTransport + session/new below 30 s per-RPC timeout so we reach 44.9 s online.
                        delay(20.seconds)
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            var opens = 0
            withProvider(
                host,
                {
                    opens++
                    w1
                },
                command = "agy",
                beforeOpenTransport = { _, _ ->
                    delay((attempt1DurationMs - 20_000L).milliseconds)
                },
            ) { provider ->
                val running = async {
                    val thrown: Throwable = assertFailsWith<Exception> {
                        request(provider, host, host.accept(user("Under 100ms remaining")))
                    }
                    assertFalse(thrown is CancellationException)
                    assertFalse(thrown is RecoverableTurnInterruptionException)
                    assertIs<AcpColdAttachTimeoutException>(thrown)
                }
                advanceTimeBy(attempt1DurationMs.milliseconds)
                runCurrent()
                assertTrue(running.isCompleted, "Must exhaust immediately without waiting 100 ms backoff")
                val timeout = running.await()
                assertEquals(attempt1DurationMs, testScheduler.currentTime - startTime)
                assertEquals(1, opens, "Must NOT open a 2nd bridge when remaining <= 100 ms")
                assertEquals("session_new_retry_backoff", timeout.stage)
                val causeRejected = assertIs<AcpSessionNewRejectedException>(timeout.cause)
                assertEquals("-32603", causeRejected.rpcCause.code)
                assertFalse(w1.isOpen)
                assertTrue(w1.prompts.tryReceive().isFailure)
                assertTrue(host.publishedAskCleanupHeads.isEmpty())
                assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single { it.askId == pendingAsk.askId }.isPending)
            }
        }
    }

    @Test
    fun agySessionNewRetryExcludesNonAgyVariantsNonNullDataInitializeNotFoundAndOtherStages() = runTest {
        // 1) Non-agy contrast with environment displayName AND client profile name containing "agy",
        // but command = "test-acp": MUST NOT retry -32603 "Failed to start Antigravity conversation".
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            var opens = 0
            withProvider(
                host,
                { opens++; wire },
                command = "test-acp",
                environmentDisplayName = "agy-thinkpad",
                clientName = "agy-profile",
            ) { provider ->
                val err = assertFailsWith<AcpSessionNewRejectedException> {
                    request(provider, host, host.accept(user("Non-agy display name")))
                }
                assertFalse(err.retryableAgyInternalError)
                assertEquals(1, opens, "Environment/profile name containing agy must NOT trigger agy retry")
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }

        // 2) Same code different text, same text different code, non-null data (with credentials & NUL),
        // "not found" / "bridge disconnected" text on session/new, and -32602 param error: ALL zero retry, zero Ask cleanup.
        data class NonRetryableCase(
            val label: String,
            val code: Int,
            val message: String,
            val data: JsonElement? = null,
        )
        val nonRetryableCases = listOf(
            NonRetryableCase("same-code-diff-text", -32603, "Failed to start Antigravity conversation."),
            NonRetryableCase("same-code-case-variant", -32603, "failed to start antigravity conversation"),
            NonRetryableCase("same-text-diff-code", -32000, AgySessionNewInternalErrorMessage),
            NonRetryableCase("non-null-empty-string-data", -32603, AgySessionNewInternalErrorMessage, JsonPrimitive("")),
            NonRetryableCase("non-null-empty-object-data", -32603, AgySessionNewInternalErrorMessage, JsonObject(emptyMap())),
            NonRetryableCase(
                "non-null-secret-data",
                -32603,
                AgySessionNewInternalErrorMessage,
                JsonPrimitive("Authorization: Bearer sk-data-secret-42\u0000"),
            ),
            NonRetryableCase("not-found-text", -32000, "Session not found while creating"),
            NonRetryableCase("bridge-disconnected-text", -32000, "bridge disconnected from backend"),
            NonRetryableCase("param-rejection", -32602, "Invalid params"),
        )
        for (case in nonRetryableCases) {
            val host = TestHost(acpSettings())
            val pendingAsk = host.createAskUser(testAskQuestion, AskUserDeliveryMode.SteerTurn)
            val wire = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, case.message, data = case.data, code = case.code)
                        true
                    } else {
                        false
                    }
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                val thrown: Throwable = assertFailsWith<Exception>(case.label) {
                    request(provider, host, host.accept(user("Case ${case.label}")))
                }
                assertFalse(thrown is RecoverableTurnInterruptionException, case.label)
                val rejected = assertIs<AcpSessionNewRejectedException>(thrown, case.label)
                assertFalse(rejected.retryableAgyInternalError, case.label)
                assertEquals(1, opens, case.label)
                assertFalse(AcpBridgeHandle.isDisconnectError(rejected), case.label)
                assertTrue(wire.prompts.tryReceive().isFailure, case.label)
                assertTrue(host.publishedAskCleanupHeads.isEmpty(), case.label)
                assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single { it.askId == pendingAsk.askId }.isPending)
                val rendered = rejected.message.orEmpty()
                assertFalse("sk-data-secret-42" in rendered, rendered)
                assertFalse('\u0000' in rendered, rendered)
                if (case.label == "non-null-secret-data") {
                    assertTrue("<redacted>" in rendered, rendered)
                }
            }
        }

        // 3) Missing sessionId in session/new response -> zero retry, non-recoverable failure.
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        reply(id, buildJsonObject {})
                        true
                    } else {
                        false
                    }
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                val err = assertFailsWith<IllegalStateException> {
                    request(provider, host, host.accept(user("Missing sid")))
                }
                assertFalse(err is RecoverableTurnInterruptionException)
                assertEquals(1, opens)
                assertTrue("no sessionId" in err.message.orEmpty(), err.message)
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }

        // 4) With existing cursor + pending Ask, initialize returning "Session not found" (even with immediate EOF)
        // MUST NOT invalidate cursor, MUST NOT clear Ask, MUST NOT fall back to session/new, zero retry.
        run {
            val host = seededHost("ext-keep-init")
            val pendingAsk = host.createAskUser(testAskQuestion, AskUserDeliveryMode.SteerTurn)
            val wire = ProviderWire(
                onInitialize = { id, _ ->
                    fail(id, "Session not found: Authorization: Bearer sk-init-secret\u0000", code = -32000)
                    finishIncoming()
                    yield()
                    yield()
                    true
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                val thrown: Throwable = assertFailsWith<Exception> {
                    request(provider, host, host.accept(user("Init not found")))
                }
                assertFalse(thrown is RecoverableTurnInterruptionException)
                val initErr = assertIs<AcpInitializeRejectedException>(thrown)
                assertEquals(1, opens)
                assertEquals(listOf("initialize"), wire.methods)
                assertEquals("ext-keep-init", host.externalId(), "initialize not-found must NOT invalidate existing cursor")
                assertTrue(host.history().none { it is StableContinuationInvalid })
                assertTrue(host.publishedAskCleanupHeads.isEmpty(), "initialize not-found must NOT cancel pending Ask")
                assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single { it.askId == pendingAsk.askId }.isPending)
                assertFalse("sk-init-secret" in initErr.message.orEmpty())
                assertFalse('\u0000' in initErr.message.orEmpty())
            }
        }

        // 5) Same -32603 "Failed to start Antigravity conversation" on initialize, resume, load, set_config_option, and prompt -> ALL zero retry.
        // 5a) initialize
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                onInitialize = { id, _ ->
                    fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                    true
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                assertFailsWith<AcpInitializeRejectedException> {
                    request(provider, host, host.accept(user("Init -32603")))
                }
                assertEquals(1, opens)
                assertEquals(listOf("initialize"), wire.methods)
            }
        }
        // 5b) resume & load
        for (fallbackToLoad in listOf(false, true)) {
            val host = seededHost("ext-keep-stage")
            val wire = ProviderWire(
                resumeUnsupportedFallbackToLoad = fallbackToLoad,
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/resume" || method == "session/load") {
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                assertFailsWith<AcpRpcException> {
                    request(provider, host, host.accept(user("Resume/load -32603")))
                }
                assertEquals(1, opens)
                assertEquals("ext-keep-stage", host.externalId())
                assertTrue(host.history().none { it is StableContinuationInvalid })
            }
        }
        // 5c) session/set_config_option
        run {
            val base = acpSettings().copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "gemini-4-neon"))),
            )
            val host = TestHost(base)
            val wire = ProviderWire(
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onSetConfigOption = { id, _ ->
                    fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                assertFailsWith<AcpConfigOptionRejectedException> {
                    request(provider, host, host.accept(user("Set option -32603")))
                }
                assertEquals(1, opens)
                assertTrue(wire.prompts.tryReceive().isFailure)
            }
        }
        // 5d) session/prompt
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { prompt ->
                    fail(prompt.id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                assertFailsWith<AcpRpcException> {
                    request(provider, host, host.accept(user("Prompt -32603")))
                }
                assertEquals(1, opens)
            }
        }
    }

    @Test
    fun agySessionNewAndEmptyCatalogShareSingleExtraOpenQuotaAnd45sBudget() = runTest {
        // 1) Bidirectional interleave A: session/new -32603 (100 ms backoff) -> Attempt 2 empty catalog ->
        // quota exhausted, zero 3rd open, preserves -32603 as suppressed.
        run {
            val start = testScheduler.currentTime
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val w2 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val wires = ArrayDeque(listOf(w1, w2))
            var opens = 0
            withProvider(host, { opens++; wires.removeFirst() }, command = "agy") { provider ->
                val running = async {
                    assertFailsWith<AcpEmptyModelCatalogException> {
                        request(provider, host, host.accept(user("Interleave -32603 -> empty")))
                    }
                }
                advanceTimeBy(100.milliseconds)
                runCurrent()
                val failure = running.await()
                assertEquals(2, opens, "Shared 1 extra open quota must prevent 3rd bridge")
                assertEquals(100L, testScheduler.currentTime - start)
                assertTrue("2 attempts" in failure.message.orEmpty(), failure.message)
                assertTrue("First failure:" in failure.message.orEmpty(), failure.message)
                assertTrue(failure.suppressedExceptions.any { it is AcpSessionNewRejectedException })
                assertFalse(w1.isOpen || w2.isOpen)
            }
        }

        // 2) Bidirectional interleave B: empty catalog (0 ms backoff) -> Attempt 2 session/new -32603 ->
        // quota exhausted immediately with ZERO 100 ms backoff and zero 3rd open, preserves empty catalog as suppressed.
        run {
            val start = testScheduler.currentTime
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            var opens = 0
            withProvider(host, { opens++; wires.removeFirst() }, command = "agy") { provider ->
                val failure = assertFailsWith<AcpSessionNewRejectedException> {
                    request(provider, host, host.accept(user("Interleave empty -> -32603")))
                }
                assertEquals(2, opens)
                assertEquals(0L, testScheduler.currentTime - start, "Empty catalog retry uses 0 ms backoff and exhausted -32603 must not delay")
                assertTrue("2 attempts" in failure.message.orEmpty(), failure.message)
                assertTrue(failure.suppressedExceptions.any { it is AcpEmptyModelCatalogException })
                assertFalse(w1.isOpen || w2.isOpen)
            }
        }

        // 3) Resume empty catalog consumes sole extra open (0 ms) -> Resume #2 hits ExternalMissing ->
        // fallback session/new hits -32603 -> quota already exhausted (zero 100 ms backoff, zero 4th open),
        // preserves BOTH empty catalog and ExternalMissing causes.
        run {
            val start = testScheduler.currentTime
            val host = seededHost("ext-interleave-missing")
            val w1 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(resumeMissing = true)
            val w3 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val wires = ArrayDeque(listOf(w1, w2, w3))
            var opens = 0
            withProvider(host, { opens++; wires.removeFirst() }, command = "agy") { provider ->
                val failure = assertFailsWith<AcpSessionNewRejectedException> {
                    request(provider, host, host.accept(user("Resume empty -> missing -> -32603")))
                }
                assertEquals(3, opens, "Resume empty consumed the sole retry quota; fallback new gets baseline 1 attempt only")
                assertEquals(0L, testScheduler.currentTime - start)
                assertNull(host.externalId())
                assertEquals(
                    listOf(StableContinuationInvalid("external_session_missing")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
                assertTrue(failure.suppressedExceptions.any { it is AcpEmptyModelCatalogException })
                assertTrue(failure.suppressedExceptions.any { it is AcpRpcException })
                assertFalse(w1.isOpen || w2.isOpen || w3.isOpen)
            }
        }

        // 4) Shared 45 s monotonic budget across ExternalMissing + session/new -32603 + 100 ms backoff + hanging 2nd new.
        run {
            val host = seededHost("ext-shared-45s")
            val w1 = ProviderWire(
                resumeMissing = true,
                onOpenSession = { method, _, _, _ ->
                    if (method == "session/resume") delay(20.seconds)
                    false
                },
            )
            val w2 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        delay(15.seconds)
                        fail(id, AgySessionNewInternalErrorMessage, data = null, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val w3 = ProviderWire(
                onOpenSession = { method, _, _, _ -> method == "session/new" }, // Hang until 45 s
            )
            val wires = ArrayDeque(listOf(w1, w2, w3))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                val running = async {
                    assertFailsWith<AcpColdAttachTimeoutException> {
                        request(provider, host, host.accept(user("Shared 45s budget across missing and -32603")))
                    }
                }
                advanceTimeBy(44_999.milliseconds)
                runCurrent()
                assertFalse(running.isCompleted)
                advanceTimeBy(1.milliseconds)
                runCurrent()
                val timeout = running.await()
                assertEquals(3, timeout.attempts)
                assertEquals(45_000L, timeout.elapsedMs)
                assertTrue(timeout.suppressedExceptions.any { it is AcpSessionNewRejectedException })
                assertTrue(timeout.suppressedExceptions.any { it is AcpRpcException })
                assertFalse(w1.isOpen || w2.isOpen || w3.isOpen)
            }
        }
    }
}
