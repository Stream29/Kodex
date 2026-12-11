@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.runtimeconfiguration

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val runtimeConfigurationCommandTransitionTest by testSuite {
    test("configurationPendingLabel, RuntimeConfigurationResult, and all 14 ReconfigureAgentExecutionRejection messages") {
        // 4-cell pending label truth table: queued beats applying.
        assertEquals("Queued for a safe point…", configurationPendingLabel(queued = true, applying = true))
        assertEquals("Queued for a safe point…", configurationPendingLabel(queued = true, applying = false))
        assertEquals("Applying configuration…", configurationPendingLabel(queued = false, applying = true))
        assertNull(configurationPendingLabel(queued = false, applying = false))

        // All 5 RuntimeConfigurationResult variants.
        assertEquals("Configuration applied.", RuntimeConfigurationResult.Applied.configurationMessage())
        val rejected = RuntimeConfigurationResult.Rejected(
            ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "busy detail"),
            "Custom rejected message",
        )
        assertEquals("busy detail", rejected.configurationMessage())
        val turnRejected = RuntimeConfigurationResult.TurnRejected(
            TurnError("cmd-1", "reconfigure_execution", "ERR", "Live turn rejection"),
        )
        assertEquals("Live turn rejection", turnRejected.configurationMessage())
        for (code in listOf("Cancelled", "PRECONDITION_FAILED", "EXECUTION_FAILED", "DIRECT_REPLAY:UnreadableNativeCheckpoint")) {
            val diagnostic = RuntimeConfigurationResult.TurnRejected(
                TurnError("cmd-1", "reconfigure_execution", code, "Cannot switch while streaming."),
            ).configurationMessage().orEmpty()
            assertTrue("Cannot switch while streaming." in diagnostic)
            assertFalse("still running" in diagnostic)
        }
        assertEquals(
            "Configuration outcome unknown. Check the current configuration.",
            RuntimeConfigurationResult.OutcomeUnknown("cmd-1").configurationMessage(),
        )
        assertNull(RuntimeConfigurationResult.Closed.configurationMessage())

        // Every single ReconfigureAgentExecutionRejection entry produces a distinct nonblank user-facing message.
        val messages = ReconfigureAgentExecutionRejection.entries.map { it.configurationMessage() }
        assertTrue(messages.all { it.isNotBlank() })
        assertEquals(ReconfigureAgentExecutionRejection.entries.size, messages.distinct().size)
    }

    test("commandId confirmation matching truth table for ResponsesModel, AcpConfiguration, and AcpOption") {
        runTest {
            // 1. ResponsesModel with explicit providerId requires all 4 fields to match.
            val ports1 = CommandTransitionPorts(
                initialRunner = RuntimeRunnerConfiguration.Responses(
                    providerId = "p-old",
                    model = OpenAiModelId("m-old"),
                    reasoning = ReasoningEffort.Low,
                    tier = ServiceTier.Default,
                    requestUserInputMode = RequestUserInputMode.AskUser,
                ),
            )
            val vm1 = createRuntimeConfigurationViewModel(ports1, backgroundScope)
            val targetResponses = RuntimeMenuSelection.ResponsesModel(
                providerId = "p-new",
                model = OpenAiModelId("m-new"),
                effort = ReasoningEffort.High,
                tier = ServiceTier.Fast,
            )
            val w1 = async { vm1.select(targetResponses) }
            runCurrent()
            val cmd1 = ports1.submissions.single().commandId
            assertEquals(RuntimeConfigurationDraft(cmd1, targetResponses), vm1.state.value.configurationDraft)

            // Partial mismatches must NOT confirm.
            ports1.publishApplied(RuntimeRunnerConfiguration.Responses("p-old", OpenAiModelId("m-new"), ReasoningEffort.High, ServiceTier.Fast, RequestUserInputMode.AskUser))
            ports1.publishApplied(RuntimeRunnerConfiguration.Responses("p-new", OpenAiModelId("m-old"), ReasoningEffort.High, ServiceTier.Fast, RequestUserInputMode.AskUser))
            ports1.publishApplied(RuntimeRunnerConfiguration.Responses("p-new", OpenAiModelId("m-new"), ReasoningEffort.Medium, ServiceTier.Fast, RequestUserInputMode.AskUser))
            ports1.publishApplied(RuntimeRunnerConfiguration.Responses("p-new", OpenAiModelId("m-new"), ReasoningEffort.High, ServiceTier.Default, RequestUserInputMode.AskUser))
            runCurrent()
            assertFalse(w1.isCompleted)

            // Exact 4-tuple match confirms Applied and clears draft.
            ports1.publishApplied(RuntimeRunnerConfiguration.Responses("p-new", OpenAiModelId("m-new"), ReasoningEffort.High, ServiceTier.Fast, RequestUserInputMode.NoQuestion))
            assertEquals(RuntimeConfigurationResult.Applied, w1.await())
            assertNull(vm1.state.value.configurationDraft)
            assertEquals("Configuration applied.", vm1.state.value.configurationFeedback)

            // 2. ResponsesModel with providerId == null inherits baseline Responses.providerId.
            val targetNullProvider = RuntimeMenuSelection.ResponsesModel(
                providerId = null,
                model = OpenAiModelId("m-next"),
                effort = ReasoningEffort.Medium,
                tier = ServiceTier.Flex,
            )
            val w2 = async { vm1.select(targetNullProvider) }
            runCurrent()
            // Wrong provider must NOT confirm when baseline had p-new.
            ports1.publishApplied(RuntimeRunnerConfiguration.Responses("p-other", OpenAiModelId("m-next"), ReasoningEffort.Medium, ServiceTier.Flex, RequestUserInputMode.AskUser))
            runCurrent()
            assertFalse(w2.isCompleted)
            ports1.publishApplied(RuntimeRunnerConfiguration.Responses("p-new", OpenAiModelId("m-next"), ReasoningEffort.Medium, ServiceTier.Flex, RequestUserInputMode.AskUser))
            assertEquals(RuntimeConfigurationResult.Applied, w2.await())

            // 3. AcpConfiguration requires exact clientConfigId and configOverrides.
            val targetAcp = RuntimeMenuSelection.AcpConfiguration("acp-1", mapOf("mode" to "plan", "model" to "opus"))
            val w3 = async { vm1.select(targetAcp) }
            runCurrent()
            ports1.publishApplied(RuntimeRunnerConfiguration.Acp("acp-2", configOverrides = mapOf("mode" to "plan", "model" to "opus")))
            ports1.publishApplied(RuntimeRunnerConfiguration.Acp("acp-1", configOverrides = mapOf("mode" to "plan")))
            runCurrent()
            assertFalse(w3.isCompleted)
            ports1.publishApplied(RuntimeRunnerConfiguration.Acp("acp-1", configOverrides = mapOf("mode" to "plan", "model" to "opus")))
            assertEquals(RuntimeConfigurationResult.Applied, w3.await())

            // 4. AcpOption requires matching baseline clientConfigId and either configOverrides or configOptions currentValue.
            val targetOption = RuntimeMenuSelection.AcpOption("effort", "max")
            val w4 = async { vm1.select(targetOption) }
            runCurrent()
            // Different ACP client with same option must NOT confirm.
            ports1.publishApplied(
                RuntimeRunnerConfiguration.Acp(
                    clientConfigId = "acp-other",
                    configOverrides = mapOf("effort" to "max"),
                    configOptions = listOf(AcpConfigOption("effort", "Effort", currentValue = "max")),
                ),
            )
            runCurrent()
            assertFalse(w4.isCompleted)
            // Same baseline ACP client with matching override confirms Applied.
            ports1.publishApplied(
                RuntimeRunnerConfiguration.Acp(
                    clientConfigId = "acp-1",
                    configOverrides = mapOf("mode" to "plan", "model" to "opus", "effort" to "max"),
                ),
            )
            assertEquals(RuntimeConfigurationResult.Applied, w4.await())
            vm1.close()
        }
    }

    test("commandId TurnError settles TurnRejected while queued, inside dequeue grace window, and ignores unrelated errors") {
        runTest {
            // Case A: TurnError arrives WHILE command is still queued -> settles immediately without waiting for dequeue.
            val portsA = CommandTransitionPorts()
            val vmA = createRuntimeConfigurationViewModel(portsA, backgroundScope)
            val target = RuntimeMenuSelection.ResponsesModel("p1", OpenAiModelId("m2"), ReasoningEffort.High, ServiceTier.Fast)
            val writeA = async { vmA.select(target) }
            runCurrent()
            val draftA = portsA.submissions.single()
            assertTrue(vmA.state.value.executionConfigurationQueued)

            // Unrelated TurnError is ignored.
            portsA.turnErrors.emit(TurnError("unrelated", "reconfigure_execution", "ERR", "ignore me"))
            runCurrent()
            assertFalse(writeA.isCompleted)

            // Matching TurnError settles immediately even though still listed in controlsSnapshot.
            val errA = TurnError(draftA.commandId, "reconfigure_execution", "UNSUPPORTED", "Rejected while queued")
            portsA.turnErrors.emit(errA)
            assertEquals(RuntimeConfigurationResult.TurnRejected(errA), writeA.await())
            assertEquals(draftA, vmA.state.value.configurationDraft)
            assertEquals("Rejected while queued", vmA.state.value.configurationFeedback)
            vmA.close()

            // Case B: TurnError arrives AFTER dequeue, inside the 2s grace window (at +1500ms) -> settles TurnRejected, not OutcomeUnknown.
            val portsB = CommandTransitionPorts()
            val vmB = createRuntimeConfigurationViewModel(portsB, backgroundScope)
            val writeB = async { vmB.select(target) }
            runCurrent()
            val draftB = portsB.submissions.single()
            portsB.dequeue()
            advanceTimeBy(1_500)
            runCurrent()
            assertFalse(writeB.isCompleted)
            portsB.turnErrors.emit(TurnError("other-during-window", "reconfigure_execution", "ERR", "ignored"))
            runCurrent()
            assertFalse(writeB.isCompleted)

            val errB = TurnError(draftB.commandId, "reconfigure_execution", "COMPACTION_FAILED", "Failed right after claim")
            portsB.turnErrors.emit(errB)
            assertEquals(RuntimeConfigurationResult.TurnRejected(errB), writeB.await())
            assertEquals(draftB, vmB.state.value.configurationDraft)
            assertEquals("Failed right after claim", vmB.state.value.configurationFeedback)
            vmB.close()
        }
    }

    test("all 4 dequeue detection paths, 2s grace window boundary, late confirmation, and reconnect timer cancellation") {
        runTest {
            val target = RuntimeMenuSelection.ResponsesModel("p1", OpenAiModelId("m2"), ReasoningEffort.High, ServiceTier.Fast)

            // Path 1: observedInQueue -> removed -> stays pending at 1999ms, OutcomeUnknown at 2000ms.
            val p1 = CommandTransitionPorts()
            val vm1 = createRuntimeConfigurationViewModel(p1, backgroundScope)
            val w1 = async { vm1.select(target) }
            runCurrent()
            val id1 = p1.submissions.single().commandId
            p1.dequeue()
            advanceTimeBy(1_999)
            runCurrent()
            assertFalse(w1.isCompleted)
            advanceTimeBy(1)
            assertEquals(RuntimeConfigurationResult.OutcomeUnknown(id1), w1.await())
            assertEquals(RuntimeConfigurationDraft(id1, target), vm1.state.value.configurationDraft)
            vm1.close()

            // Path 2: single version bump (+1) without command stays Waiting; conflated bump (+2) triggers OutcomeUnknown after 2s.
            val p2 = CommandTransitionPorts(enqueueInSnapshotOnSubmit = false)
            val vm2 = createRuntimeConfigurationViewModel(p2, backgroundScope)
            val w2 = async { vm2.select(target) }
            runCurrent()
            val id2 = p2.submissions.single().commandId
            // Single bump (0 -> 1) does NOT imply enqueue+claim conflation.
            p2.controlsSnapshot.value = ControlsSnapshot(1L, emptyList())
            advanceTimeBy(5_000)
            runCurrent()
            assertFalse(w2.isCompleted)
            // Bump to 2 (2 - 0 >= 2) detects conflated enqueue+claim.
            p2.controlsSnapshot.value = ControlsSnapshot(2L, emptyList())
            advanceTimeBy(1_999)
            runCurrent()
            assertFalse(w2.isCompleted)
            advanceTimeBy(1)
            assertEquals(RuntimeConfigurationResult.OutcomeUnknown(id2), w2.await())
            vm2.close()

            // Path 3: version reset (snapshot.version < baselineVersion) triggers OutcomeUnknown after 2s.
            val p3 = CommandTransitionPorts(initialVersion = 10L, enqueueInSnapshotOnSubmit = false)
            val vm3 = createRuntimeConfigurationViewModel(p3, backgroundScope)
            val w3 = async { vm3.select(target) }
            runCurrent()
            val id3 = p3.submissions.single().commandId
            p3.controlsSnapshot.value = ControlsSnapshot(1L, emptyList())
            advanceTimeBy(2_000)
            assertEquals(RuntimeConfigurationResult.OutcomeUnknown(id3), w3.await())
            vm3.close()

            // Path 4: baselineVersion == null (disconnected at submit) waits while null, then OutcomeUnknown 2s after empty resnapshot.
            val p4 = CommandTransitionPorts(initialVersion = null, enqueueInSnapshotOnSubmit = false)
            val vm4 = createRuntimeConfigurationViewModel(p4, backgroundScope)
            val w4 = async { vm4.select(target) }
            runCurrent()
            val id4 = p4.submissions.single().commandId
            advanceTimeBy(10_000)
            runCurrent()
            assertFalse(w4.isCompleted)
            p4.controlsSnapshot.value = ControlsSnapshot(0L, emptyList())
            advanceTimeBy(1_999)
            runCurrent()
            assertFalse(w4.isCompleted)
            advanceTimeBy(1)
            assertEquals(RuntimeConfigurationResult.OutcomeUnknown(id4), w4.await())
            vm4.close()

            // Late confirmation inside the 2s dequeue grace window cancels timer and settles Applied.
            val p5 = CommandTransitionPorts()
            val vm5 = createRuntimeConfigurationViewModel(p5, backgroundScope)
            val w5 = async { vm5.select(target) }
            runCurrent()
            p5.dequeue()
            advanceTimeBy(1_500)
            runCurrent()
            assertFalse(w5.isCompleted)
            p5.publishApplied(RuntimeRunnerConfiguration.Responses("p1", OpenAiModelId("m2"), ReasoningEffort.High, ServiceTier.Fast, RequestUserInputMode.AskUser))
            assertEquals(RuntimeConfigurationResult.Applied, w5.await())
            assertNull(vm5.state.value.configurationDraft)
            vm5.close()

            // Reconnect (appliedRunner = null) during the 2s window cancels timer; never prematurely emits OutcomeUnknown.
            val p6 = CommandTransitionPorts()
            val vm6 = createRuntimeConfigurationViewModel(p6, backgroundScope)
            val w6 = async { vm6.select(target) }
            runCurrent()
            p6.dequeue()
            advanceTimeBy(1_000)
            runCurrent()
            p6.appliedRunner.value = null
            advanceTimeBy(10_000)
            runCurrent()
            assertFalse(w6.isCompleted)
            p6.publishApplied(RuntimeRunnerConfiguration.Responses("p1", OpenAiModelId("m2"), ReasoningEffort.High, ServiceTier.Fast, RequestUserInputMode.AskUser))
            assertEquals(RuntimeConfigurationResult.Applied, w6.await())
            vm6.close()
        }
    }

    test("superseding concurrent command isolates draft/feedback, mismatched receipt cleans up, and close cancels queued wait") {
        runTest {
            val firstTarget = RuntimeMenuSelection.ResponsesModel("p1", OpenAiModelId("m-first"), ReasoningEffort.Low, ServiceTier.Default)
            val secondTarget = RuntimeMenuSelection.ResponsesModel("p1", OpenAiModelId("m-second"), ReasoningEffort.High, ServiceTier.Fast)

            val ports = CommandTransitionPorts()
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope)

            val firstWait = async { vm.select(firstTarget) }
            runCurrent()
            val firstDraft = ports.submissions[0]
            assertEquals(firstDraft, vm.state.value.configurationDraft)

            val secondWait = async { vm.select(secondTarget) }
            runCurrent()
            val secondDraft = ports.submissions[1]
            assertEquals(secondDraft, vm.state.value.configurationDraft)

            // First command fails with TurnError -> caller 1 gets TurnRejected, but VM draft/feedback for command 2 stay intact!
            val firstError = TurnError(firstDraft.commandId, "reconfigure_execution", "SUPERSEDED", "First failed")
            ports.turnErrors.emit(firstError)
            assertEquals(RuntimeConfigurationResult.TurnRejected(firstError), firstWait.await())
            assertEquals(secondDraft, vm.state.value.configurationDraft)
            assertNull(vm.state.value.configurationFeedback)

            // Second command confirms Applied -> clears draft and publishes applied feedback.
            ports.publishApplied(RuntimeRunnerConfiguration.Responses("p1", OpenAiModelId("m-second"), ReasoningEffort.High, ServiceTier.Fast, RequestUserInputMode.AskUser))
            assertEquals(RuntimeConfigurationResult.Applied, secondWait.await())
            assertNull(vm.state.value.configurationDraft)
            assertEquals("Configuration applied.", vm.state.value.configurationFeedback)

            // Mismatched admission receipt ID throws IllegalStateException and cleans up applying state.
            ports.wrongReceiptId = "wrong-receipt-id"
            assertFailsWith<IllegalStateException> { vm.select(firstTarget) }
            ports.wrongReceiptId = null
            ports.dequeue()
            runCurrent()
            assertNull(vm.state.value.pendingConfigurationLabel)

            // Closing VM while a queued command is waiting cancels the caller wait and freezes state.
            val queuedWait = async { vm.select(firstTarget) }
            runCurrent()
            assertFalse(queuedWait.isCompleted)
            vm.close()
            assertFailsWith<CancellationException> { queuedWait.await() }
            assertTrue(vm.state.value.closed)
            assertNull(vm.state.value.pendingConfigurationLabel)
            assertTrue(vm.controls.value.isEmpty())
            assertEquals(RuntimeConfigurationResult.Closed, vm.select(secondTarget))
        }
    }
}

private class CommandTransitionPorts(
    initialRunner: RuntimeRunnerConfiguration = RuntimeRunnerConfiguration.Responses(
        providerId = "p1",
        model = OpenAiModelId("m-initial"),
        reasoning = ReasoningEffort.Medium,
        tier = ServiceTier.Default,
        requestUserInputMode = RequestUserInputMode.AskUser,
    ),
    initialVersion: Long? = 0L,
    private val enqueueInSnapshotOnSubmit: Boolean = true,
) : RuntimeConfigurationDependencies {
    override val runner = MutableStateFlow(initialRunner)
    override val appliedRunner = MutableStateFlow<RuntimeRunnerConfiguration?>(initialRunner)
    override val providerCatalog = MutableStateFlow(emptyList<ProviderCatalogEntry>())
    override val effectiveEnvironmentId = MutableStateFlow("env-local")
    override val acpClients = MutableStateFlow(emptyList<AcpClientConfig>())
    override val controlsSnapshot = MutableStateFlow(initialVersion?.let { ControlsSnapshot(it, emptyList()) })
    override val turnErrors = MutableSharedFlow<TurnError>()

    val submissions = mutableListOf<RuntimeConfigurationDraft>()
    var admissionGate: CompletableDeferred<Unit>? = null
    var wrongReceiptId: String? = null

    override suspend fun submitConfiguration(
        commandId: String,
        selection: RuntimeMenuSelection,
    ): RuntimeConfigurationSubmission {
        submissions += RuntimeConfigurationDraft(commandId, selection)
        if (enqueueInSnapshotOnSubmit) {
            val current = controlsSnapshot.value
            val nextVersion = (current?.version ?: -1L) + 1L
            val existing = current?.commands.orEmpty()
            controlsSnapshot.value = ControlsSnapshot(
                version = nextVersion,
                commands = existing + TurnControl.ReconfigureExecution(
                    commandId = commandId,
                    targetEpoch = null,
                    intent = ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("queued")),
                ),
            )
        }
        admissionGate?.await()
        return RuntimeConfigurationSubmission.Accepted(TurnControlAccepted(wrongReceiptId ?: commandId))
    }

    fun dequeue() {
        val nextVersion = (controlsSnapshot.value?.version ?: -1L) + 1L
        controlsSnapshot.value = ControlsSnapshot(nextVersion, emptyList())
    }

    fun publishApplied(next: RuntimeRunnerConfiguration) {
        runner.value = next
        appliedRunner.value = next
    }

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult = error("Not used directly")

    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
}
