package io.github.stream29.kodex.app.schedules

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummaryStore
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.createAgentSummaryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val dialogBaseInstant = Instant.parse("2030-05-01T12:00:00Z")
private val dialogLaterInstant = Instant.parse("2030-06-01T09:30:00Z")

val scheduleDialogHandleTest by testSuite {
    val rootId = AgentId(42)
    val baseItem = ScheduleItem(
        scheduleId = 101L,
        description = "Daily check",
        message = "Review build logs",
        cron = "CRON_TZ=Asia/Shanghai 0 9 * * *",
        nextTriggerAt = dialogBaseInstant,
        enabled = true,
    )

    test("1. Edit requires live, idle, valid non-empty delta while Delete skips edit validation") {
        val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val editHandle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)

        // Initial unchanged draft cannot submit.
        val initial = editHandle.project(catalog.state.value)
        assertTrue(initial.live)
        assertTrue(initial.visible)
        assertFalse(initial.shouldAutoDismiss)
        assertTrue(initial.canEdit)
        assertTrue(initial.canDismiss)
        assertFalse(initial.canSubmit)
        assertNull(initial.validationError)
        assertFalse(editHandle.submit())
        assertTrue(catalog.submissions.isEmpty())

        // Invalid draft exposes validationError and refuses submit.
        editHandle.updateDraft { it.copy(description = "   ") }
        val invalid = editHandle.project(catalog.state.value)
        assertNotNull(invalid.validationError)
        assertFalse(invalid.canSubmit)
        assertFalse(editHandle.submit())
        assertTrue(catalog.submissions.isEmpty())

        // Canonical-equivalent cron counts as unchanged and refuses submit.
        editHandle.updateDraft {
            it.copy(description = baseItem.description, cron = "  CRON_TZ=Asia/Shanghai   0  9 * * * ")
        }
        val unchangedAgain = editHandle.project(catalog.state.value)
        assertNull(unchangedAgain.validationError)
        assertFalse(unchangedAgain.canSubmit)
        assertFalse(editHandle.submit())

        // Background catalog refresh does not overwrite the fixed baseline or current draft.
        editHandle.updateDraft { it.copy(description = "Refined check", message = "Check logs and metrics") }
        val refreshedItem = baseItem.copy(description = "Server renamed", message = "Server message")
        catalog.mutableState.value = catalogStateWith(rootId, refreshedItem)
        val afterRefresh = editHandle.project(catalog.state.value)
        assertEquals(baseItem, editHandle.baseline)
        assertEquals("Refined check", afterRefresh.draft.description)
        assertTrue(afterRefresh.canSubmit)

        // Authoritative live check in submit() rejects when live catalog drops target even if caller saw stale snapshot.
        val staleLiveSnapshot = catalog.state.value
        assertTrue(editHandle.project(staleLiveSnapshot).canSubmit)
        catalog.mutableState.value = catalogStateWithoutSchedules()
        assertFalse(editHandle.submit())
        assertTrue(catalog.submissions.isEmpty())

        // Restoring live target allows valid delta submit.
        catalog.mutableState.value = catalogStateWith(rootId, baseItem)
        assertTrue(editHandle.submit())
        assertEquals(1, catalog.submissions.size)
        val editSubmission = catalog.submissions.single()
        assertEquals(rootId, editSubmission.rootAgentId)
        assertEquals(baseItem.scheduleId, editSubmission.scheduleId)
        assertEquals(
            ScheduleMutation.Edit(description = "Refined check", message = "Check logs and metrics"),
            editSubmission.mutation,
        )

        // Delete skips edit field validation even for a baseline with blank fields and invalid cron.
        val malformedBaseline = ScheduleItem(
            scheduleId = 202L,
            description = "   ",
            message = "",
            cron = "not-a-valid-cron",
            nextTriggerAt = null,
            enabled = false,
        )
        val deleteCatalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, malformedBaseline))
        val deleteHandle = createScheduleDialogHandle(deleteCatalog, rootId, malformedBaseline, ScheduleDialogIntent.Delete)
        val deleteState = deleteHandle.project(deleteCatalog.state.value)
        assertNull(deleteState.validationError)
        assertFalse(deleteState.canEdit)
        assertTrue(deleteState.canDismiss)
        assertTrue(deleteState.canSubmit)
        assertTrue(deleteState.visible)

        // updateDraft is ignored in Delete mode.
        val draftBefore = deleteHandle.state.value.draft
        deleteHandle.updateDraft { it.copy(description = "Changed") }
        assertEquals(draftBefore, deleteHandle.state.value.draft)

        assertTrue(deleteHandle.submit())
        assertEquals(1, deleteCatalog.submissions.size)
        assertEquals(ScheduleMutation.Delete, deleteCatalog.submissions.single().mutation)
    }

    test("2. While pending, updateDraft, submit, and dismiss are all rejected by command authority") {
        val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)
        handle.updateDraft { it.copy(description = "Updated") }
        assertTrue(handle.submit())

        val pendingState = handle.project(catalog.state.value)
        assertTrue(pendingState.pending)
        assertEquals(1L, pendingState.pendingAttempt)
        assertFalse(pendingState.canEdit)
        assertFalse(pendingState.canDismiss)
        assertFalse(pendingState.canSubmit)

        // Command-side rejections while in flight.
        handle.updateDraft { it.copy(description = "Should be ignored", message = "Ignored") }
        assertEquals("Updated", handle.state.value.draft.description)
        assertEquals(baseItem.message, handle.state.value.draft.message)

        assertFalse(handle.submit())
        assertEquals(1, catalog.submissions.size)

        assertFalse(handle.dismiss())
        assertFalse(handle.state.value.closed)
    }

    test("3. Target disappearing while pending stays waiting, closes on success, and keeps draft plus error on failure") {
        // Case A: target disappears while pending -> receipt succeeds -> closes handle.
        val successCatalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val successHandle = createScheduleDialogHandle(successCatalog, rootId, baseItem, ScheduleDialogIntent.Edit)
        successHandle.updateDraft { it.copy(description = "Saved before vanish") }
        assertTrue(successHandle.submit())
        val successDeferred = successCatalog.submissions.single().deferred

        successCatalog.mutableState.value = catalogStateWithoutSchedules()
        val waitingGone = successHandle.project(successCatalog.state.value)
        assertFalse(waitingGone.live)
        assertTrue(waitingGone.pending)
        assertTrue(waitingGone.visible)
        assertFalse(waitingGone.shouldAutoDismiss)
        assertFalse(waitingGone.canDismiss)
        assertFalse(waitingGone.canSubmit)

        successDeferred.complete(null)
        assertTrue(successHandle.awaitPending())
        val closedAfterSuccess = successHandle.project(successCatalog.state.value)
        assertTrue(closedAfterSuccess.closed)
        assertFalse(closedAfterSuccess.pending)
        assertFalse(closedAfterSuccess.visible)
        assertFalse(closedAfterSuccess.shouldAutoDismiss)
        assertNull(closedAfterSuccess.actionError)

        // Closed state is irreversible: updateDraft/submit reject, dismiss is idempotent.
        successHandle.updateDraft { it.copy(description = "After close") }
        assertEquals("Saved before vanish", successHandle.state.value.draft.description)
        assertFalse(successHandle.submit())
        assertTrue(successHandle.dismiss())

        // Case B: target disappears while pending -> receipt fails -> preserves draft & full diagnostic, canSubmit=false, canDismiss=true.
        val failCatalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val failHandle = createScheduleDialogHandle(failCatalog, rootId, baseItem, ScheduleDialogIntent.Edit)
        failHandle.updateDraft { it.copy(description = "Draft to preserve", message = "Detailed prompt") }
        assertTrue(failHandle.submit())
        val failDeferred = failCatalog.submissions.single().deferred

        failCatalog.mutableState.value = catalogStateWithoutSchedules()
        val fullError = "Could not update schedule #101: SCHEDULE_NOT_FOUND (backend 404)"
        failDeferred.complete(fullError)
        assertFalse(failHandle.awaitPending())

        val failedGone = failHandle.project(failCatalog.state.value)
        assertFalse(failedGone.live)
        assertFalse(failedGone.pending)
        assertFalse(failedGone.closed)
        assertTrue(failedGone.visible)
        assertFalse(failedGone.shouldAutoDismiss)
        assertEquals(fullError, failedGone.actionError)
        assertEquals("Draft to preserve", failedGone.draft.description)
        assertEquals("Detailed prompt", failedGone.draft.message)
        assertFalse(failedGone.canSubmit)
        assertTrue(failedGone.canDismiss)

        assertFalse(failHandle.submit())
        assertEquals(1, failCatalog.submissions.size)
        assertTrue(failHandle.dismiss())
        assertTrue(failHandle.state.value.closed)
    }

    test("4. Target disappearing while idle and error-free sets shouldAutoDismiss=true and visible=false") {
        val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)

        catalog.mutableState.value = catalogStateWithoutSchedules()
        val gone = handle.project(catalog.state.value)
        assertFalse(gone.live)
        assertFalse(gone.pending)
        assertNull(gone.actionError)
        assertTrue(gone.shouldAutoDismiss)
        assertFalse(gone.visible)
        assertFalse(gone.canSubmit)
        assertTrue(gone.canDismiss)

        assertTrue(handle.dismiss())
        val dismissed = handle.project(catalog.state.value)
        assertTrue(dismissed.closed)
        assertFalse(dismissed.shouldAutoDismiss)
        assertFalse(dismissed.visible)
    }

    test("5. Live target failure preserves draft and diagnostic, allowing direct or edited retry that clears old error") {
        val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)

        handle.updateDraft { it.copy(description = "Attempt 1") }
        assertTrue(handle.submit())
        val attempt1 = handle.state.value.pendingAttempt
        assertEquals(1L, attempt1)

        val err1 = "Could not update schedule #101: upstream timeout 504"
        catalog.submissions[0].deferred.complete(err1)
        assertFalse(handle.awaitPending())

        val afterErr1 = handle.project(catalog.state.value)
        assertEquals(err1, afterErr1.actionError)
        assertEquals("Attempt 1", afterErr1.draft.description)
        assertTrue(afterErr1.canEdit)
        assertTrue(afterErr1.canDismiss)
        assertTrue(afterErr1.canSubmit)
        assertTrue(afterErr1.visible)

        // Direct retry without changing draft clears old diagnostic and advances attempt token.
        assertTrue(handle.submit())
        val attempt2 = handle.state.value.pendingAttempt
        assertEquals(2L, attempt2)
        assertNull(handle.state.value.actionError)
        assertEquals(ScheduleMutation.Edit(description = "Attempt 1"), catalog.submissions[1].mutation)

        val err2 = "Could not update schedule #101: conflict 409"
        catalog.submissions[1].deferred.complete(err2)
        assertFalse(handle.awaitPending())
        assertEquals(err2, handle.state.value.actionError)

        // Editing draft retains diagnostic until retry submit, then retry clears diagnostic and submits latest draft.
        handle.updateDraft {
            it.copy(
                description = "Attempt 3",
                mode = ScheduleEditMode.At,
                at = dialogLaterInstant.toString(),
            )
        }
        assertEquals(err2, handle.state.value.actionError)
        assertTrue(handle.submit())
        assertEquals(3L, handle.state.value.pendingAttempt)
        assertNull(handle.state.value.actionError)
        assertEquals(
            ScheduleMutation.Edit(
                trigger = ScheduleTriggerSpec.At(dialogLaterInstant),
                description = "Attempt 3",
            ),
            catalog.submissions[2].mutation,
        )

        catalog.submissions[2].deferred.complete(null)
        assertTrue(handle.awaitPending())
        assertTrue(handle.state.value.closed)
        assertNull(handle.state.value.actionError)
    }

    test("6. Catalog actionError changes from sidebar pause/resume do not leak into or clear dialog state") {
        val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)

        // Catalog error set while dialog has no error.
        catalog.mutableState.value = catalog.state.value.copy(actionError = "Sidebar toggle error #999")
        val noDialogError = handle.project(catalog.state.value)
        assertNull(noDialogError.actionError)
        assertFalse(noDialogError.closed)
        assertTrue(noDialogError.visible)

        // Dialog produces its own error; subsequent catalog error overwrite or clear leaves dialog error intact.
        handle.updateDraft { it.copy(description = "Dialog edit") }
        assertTrue(handle.submit())
        val dialogErr = "Dialog failure: permission denied"
        catalog.submissions.single().deferred.complete(dialogErr)
        assertFalse(handle.awaitPending())

        catalog.mutableState.value = catalog.state.value.copy(actionError = "Another sidebar toggle error")
        assertEquals(dialogErr, handle.project(catalog.state.value).actionError)

        catalog.mutableState.value = catalog.state.value.copy(actionError = null)
        assertEquals(dialogErr, handle.project(catalog.state.value).actionError)
        assertFalse(handle.state.value.closed)

        // Even when target disappears and catalog actionError is null, dialog's own error prevents auto-dismiss.
        catalog.mutableState.value = catalogStateWithoutSchedules(actionError = null)
        val goneWithOwnError = handle.project(catalog.state.value)
        assertEquals(dialogErr, goneWithOwnError.actionError)
        assertTrue(goneWithOwnError.visible)
        assertFalse(goneWithOwnError.shouldAutoDismiss)
    }

    test("7. Observer unmount/remount preserves in-flight receipt without resending, and external cancel records unknown outcome") {
        // 7a. Unmounted while still in flight, remounted before completion.
        run {
            val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
            val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)
            handle.updateDraft { it.copy(description = "Survives remount (in-flight)") }
            assertTrue(handle.submit())
            val deferred = catalog.submissions.single().deferred

            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val firstObserver = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    handle.awaitPending()
                }
                assertTrue(firstObserver.isActive)
                firstObserver.cancel()
                firstObserver.join()

                assertFalse(deferred.isCancelled)
                assertTrue(handle.state.value.pending)
                assertEquals(1L, handle.state.value.pendingAttempt)
                assertEquals("Survives remount (in-flight)", handle.state.value.draft.description)

                var secondResult: Boolean? = null
                val secondObserver = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    secondResult = handle.awaitPending()
                }
                deferred.complete(null)
                secondObserver.join()

                assertEquals(true, secondResult)
                assertTrue(handle.state.value.closed)
                assertEquals(1, catalog.submissions.size)
            } finally {
                scope.cancel()
            }
        }

        // 7b. Completed successfully while unmounted, remounted observer consumes original receipt with zero resends.
        run {
            val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
            val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)
            handle.updateDraft { it.copy(description = "Completed while hidden") }
            assertTrue(handle.submit())
            val deferred = catalog.submissions.single().deferred

            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val firstObserver = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    handle.awaitPending()
                }
                firstObserver.cancel()
                firstObserver.join()

                deferred.complete(null)
                assertTrue(handle.state.value.pending)
                assertFalse(handle.state.value.closed)

                assertTrue(handle.awaitPending())
                assertTrue(handle.state.value.closed)
                assertFalse(handle.state.value.pending)
                assertEquals(1, catalog.submissions.size)
            } finally {
                scope.cancel()
            }
        }

        // 7c. Completed with failure while unmounted, remounted observer consumes original diagnostic and keeps draft.
        run {
            val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
            val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)
            handle.updateDraft { it.copy(description = "Failed while hidden") }
            assertTrue(handle.submit())
            val deferred = catalog.submissions.single().deferred

            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val firstObserver = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    handle.awaitPending()
                }
                firstObserver.cancel()
                firstObserver.join()

                val failure = "Could not update schedule #101: backend rejected 409"
                deferred.complete(failure)

                assertFalse(handle.awaitPending())
                assertFalse(handle.state.value.pending)
                assertFalse(handle.state.value.closed)
                assertEquals(failure, handle.state.value.actionError)
                assertEquals("Failed while hidden", handle.state.value.draft.description)
                assertEquals(1, catalog.submissions.size)
            } finally {
                scope.cancel()
            }
        }

        // 7d. Observer stays active while catalog Deferred is externally cancelled -> unknown-outcome diagnostic, not success, no retry.
        run {
            val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
            val handle = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)
            handle.updateDraft { it.copy(description = "Cancelled externally") }
            assertTrue(handle.submit())
            val deferred = catalog.submissions.single().deferred

            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                var result: Boolean? = null
                val observer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    result = handle.awaitPending()
                }
                deferred.cancel(CancellationException("Catalog closed"))
                observer.join()

                assertEquals(false, result)
                assertFalse(handle.state.value.pending)
                assertFalse(handle.state.value.closed)
                assertEquals("Cancelled externally", handle.state.value.draft.description)
                val diagnostic = assertNotNull(handle.state.value.actionError)
                assertTrue("Catalog closed" in diagnostic, diagnostic)
                assertTrue("cancelled" in diagnostic.lowercase(), diagnostic)
                assertEquals(1, catalog.submissions.size)
            } finally {
                scope.cancel()
            }
        }
    }

    test("8. Two independent handles for the same schedule do not share draft, error, or close state") {
        val catalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        val first = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)
        val second = createScheduleDialogHandle(catalog, rootId, baseItem, ScheduleDialogIntent.Edit)

        first.updateDraft { it.copy(description = "First handle edit") }
        second.updateDraft { it.copy(description = "Second handle edit") }
        assertEquals("First handle edit", first.state.value.draft.description)
        assertEquals("Second handle edit", second.state.value.draft.description)

        assertTrue(first.submit())
        assertTrue(second.submit())
        assertEquals(2, catalog.submissions.size)

        // First handle's receipt succeeds and closes only first; second stays pending with its own draft.
        catalog.submissions[0].deferred.complete(null)
        assertTrue(first.awaitPending())
        assertTrue(first.state.value.closed)
        assertFalse(second.state.value.closed)
        assertTrue(second.state.value.pending)
        assertNull(second.state.value.actionError)
        assertEquals("Second handle edit", second.state.value.draft.description)

        // Second handle's receipt fails independently without altering first.
        catalog.submissions[1].deferred.complete("Second failed independently")
        assertFalse(second.awaitPending())
        assertEquals("Second failed independently", second.state.value.actionError)
        assertFalse(second.state.value.closed)
        assertTrue(first.state.value.closed)
        assertNull(first.state.value.actionError)
    }

    test("9. Creating and using ScheduleDialogHandle never subscribes to catalog.state or triggers extra list RPCs") {
        // Part A: deterministic subscriptionCount check against fake catalog.
        val fakeCatalog = FakeSchedulesCatalogViewModel(catalogStateWith(rootId, baseItem))
        assertEquals(0, fakeCatalog.mutableState.subscriptionCount.value)

        val handle = createScheduleDialogHandle(fakeCatalog, rootId, baseItem, ScheduleDialogIntent.Edit)
        assertEquals(0, fakeCatalog.mutableState.subscriptionCount.value)

        handle.updateDraft { it.copy(description = "No subscription") }
        handle.project(fakeCatalog.state.value)
        assertTrue(handle.submit())
        assertEquals(0, fakeCatalog.mutableState.subscriptionCount.value)

        fakeCatalog.submissions.single().deferred.complete(null)
        assertTrue(handle.awaitPending())
        assertEquals(0, fakeCatalog.mutableState.subscriptionCount.value)

        // Part B: real SchedulesCatalogViewModel confirms zero list RPCs until an external state collector subscribes.
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val changes = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
            var listCalls = 0
            val port = SchedulesCatalogPort(
                changes = changes,
                list = {
                    listCalls++
                    listOf(
                        ManagedScheduleEntry(
                            record = ScheduleRecord(
                                scheduleId = baseItem.scheduleId,
                                agentId = rootId,
                                triggerAt = dialogBaseInstant,
                                description = baseItem.description,
                                message = baseItem.message,
                                cron = baseItem.cron,
                                createdAt = dialogBaseInstant,
                            ),
                            rootAgentId = rootId,
                            sessionName = "Session 42",
                            cwd = "/repo/kodex",
                            environmentId = "env-1",
                            environmentOnline = true,
                            createdAt = dialogBaseInstant,
                            updatedAt = dialogBaseInstant,
                        ),
                    )
                },
                update = { _, _ -> },
                delete = { _ -> },
            )
            val realCatalog = createSchedulesCatalogViewModel(
                scope = scope,
                port = port,
                actions = DialogTestNoopSessionActions(createAgentSummaryStore()),
            )
            val realHandle = createScheduleDialogHandle(realCatalog, rootId, baseItem, ScheduleDialogIntent.Edit)
            realHandle.updateDraft { it.copy(description = "Still no RPC") }
            realHandle.project(realCatalog.state.value)
            assertFalse(realHandle.submit())
            yield()
            assertEquals(0, listCalls)
            assertTrue(realHandle.dismiss())
            yield()
            assertEquals(0, listCalls)

            // Only a real external subscription to realCatalog.state triggers the single list RPC.
            val loaded = realCatalog.state.first { !it.loading }
            assertEquals(1, listCalls)
            assertTrue(
                createScheduleDialogHandle(realCatalog, rootId, baseItem, ScheduleDialogIntent.Edit)
                    .project(loaded)
                    .live,
            )

            realCatalog.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }
}

private data class RecordedMutation(
    val rootAgentId: AgentId,
    val scheduleId: Long,
    val mutation: ScheduleMutation,
    val deferred: CompletableDeferred<String?>,
)

private class FakeSchedulesCatalogViewModel(
    initialState: SchedulesCatalogState,
) : SchedulesCatalogViewModel {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<SchedulesCatalogState> = mutableState.asStateFlow()
    val submissions = mutableListOf<RecordedMutation>()

    override fun refresh() = Unit
    override fun toggleSession(rootAgentId: AgentId) = Unit
    override fun clearActionError() {
        mutableState.value = mutableState.value.copy(actionError = null)
    }

    override fun submitScheduleMutation(
        rootAgentId: AgentId,
        scheduleId: Long,
        mutation: ScheduleMutation,
    ): Deferred<String?> {
        val deferred = CompletableDeferred<String?>()
        submissions += RecordedMutation(rootAgentId, scheduleId, mutation, deferred)
        return deferred
    }

    override suspend fun open(rootAgentId: AgentId) = Unit
    override suspend fun rename(rootAgentId: AgentId) = Unit
    override suspend fun requestDelete(rootAgentId: AgentId) = Unit
    override fun close() = Unit
}

private class DialogTestNoopSessionActions(
    override val store: AgentSummaryStore,
) : SessionGroupActions {
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = Unit
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
    override suspend fun open(rootAgentId: AgentId) = Unit
    override suspend fun rename(rootAgentId: AgentId) = Unit
    override suspend fun requestDelete(rootAgentId: AgentId) = Unit
}

private fun catalogStateWith(
    rootAgentId: AgentId,
    vararg items: ScheduleItem,
    actionError: String? = null,
): SchedulesCatalogState = SchedulesCatalogState(
    groups = listOf(
        ScheduleEnvironmentGroup(
            environmentId = "env-1",
            directories = listOf(
                ScheduleDirectoryGroup(
                    cwd = "/repo/kodex",
                    sessions = listOf(
                        ScheduleSessionGroup(
                            rootAgentId = rootAgentId,
                            expanded = true,
                            items = items.toList(),
                        ),
                    ),
                ),
            ),
        ),
    ),
    loading = false,
    loadError = null,
    actionError = actionError,
)

private fun catalogStateWithoutSchedules(actionError: String? = null): SchedulesCatalogState =
    SchedulesCatalogState(
        groups = emptyList(),
        loading = false,
        loadError = null,
        actionError = actionError,
    )
