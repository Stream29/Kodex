@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.application.contract

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FrontendToastHostTest {
    @Test fun normalizationThrottlesDuplicatesUntilDismissed() = runTest {
        val host = FrontendToastHost(backgroundScope, testScheduler.timeSource)
        host.show("first payload", FrontendToastSeverity.Warning, key = "  Connection  LOST  ")
        val first = host.toasts.value.single()
        host.show("different request ID", FrontendToastSeverity.Warning, key = "connection lost")
        assertEquals(listOf(first), host.toasts.value)
        host.dismissToast(first.id)
        host.show("new attempt", FrontendToastSeverity.Warning, key = "CONNECTION LOST")
        assertNotEquals(first.id, host.toasts.value.single().id)
        assertEquals("new attempt", host.toasts.value.single().message)
        host.dismissToast(first.id)
        assertEquals(1, host.toasts.value.size)
    }

    @Test fun persistentNoticesDoNotBlockNewErrorsAndAnOngoingNoticeCanUpdateInPlace() = runTest {
        val host = FrontendToastHost(backgroundScope, testScheduler.timeSource)
        for (index in 1..3) host.show("persistent $index", FrontendToastSeverity.Warning, persistent = true)
        host.show("new failure", FrontendToastSeverity.Error)
        assertEquals(listOf("persistent 2", "persistent 3", "new failure"), host.toasts.value.map { it.message })

        host.updatePersistent("outage", "stream A", FrontendToastSeverity.Warning)
        val id = host.toasts.value.single { it.message == "stream A" }.id
        host.updatePersistent("outage", "stream A and stream B", FrontendToastSeverity.Warning)
        assertEquals(id, host.toasts.value.single { it.message == "stream A and stream B" }.id)
        host.updatePersistent("outage", null, FrontendToastSeverity.Warning)
        assertTrue(host.toasts.value.none { it.id == id })
    }

    @Test fun oldestTemporaryIsEvictedAndPersistentNoticeSurvivesExpiration() = runTest {
        val host = FrontendToastHost(backgroundScope, testScheduler.timeSource)
        host.show("auth expired", FrontendToastSeverity.Error, persistent = true)
        for (index in 1..3) host.show("temporary $index", FrontendToastSeverity.Info)
        assertEquals(listOf("auth expired", "temporary 2", "temporary 3"), host.toasts.value.map { it.message })
        runCurrent()
        advanceTimeBy(6_000)
        runCurrent()
        val auth = host.toasts.value.single()
        assertEquals("auth expired", auth.message)
        assertTrue(auth.persistent)
        host.dismissToast(auth.id)
        assertTrue(host.toasts.value.isEmpty())
    }
}
