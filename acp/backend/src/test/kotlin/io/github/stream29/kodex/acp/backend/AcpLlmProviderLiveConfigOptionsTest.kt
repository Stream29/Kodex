package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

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
                assertFailsWith<AcpRpcException> {
                    request(provider, host, host.accept(user("Must not send prompt")))
                }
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
}
