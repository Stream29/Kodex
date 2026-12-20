package io.github.stream29.kodex.app.applicationpreferences

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.NewLineKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val applicationPreferencesLocalDataTest by testSuite {
    test("TUI default omits clearLocalBrowserData and treats clearLocalBrowserData() as a no-op") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val widths = MutableStateFlow(24 to 24)
            val key = MutableStateFlow(NewLineKey.ShiftEnter)
            val deps = object : ApplicationPreferencesDependencies {
                override val widths = widths
                override val newLineKey = key
                override fun setLeftWidth(columns: Int) = Unit
                override fun setRightWidth(columns: Int) = Unit
                override fun setNewLineKey(newLineKey: NewLineKey) = Unit
                override fun reportFailure(failure: Throwable) = Unit
                override fun dismissFailure() = Unit
            }
            val vm = createApplicationPreferencesViewModel(deps, scope)
            assertFalse(vm.state.value.canClearLocalBrowserData)
            assertFalse(vm.state.value.clearingLocalBrowserData)
            assertFalse(vm.state.value.clearLocalBrowserDataCompleted)
            assertNull(vm.state.value.clearLocalBrowserDataError)

            vm.clearLocalBrowserData()
            yield()
            assertFalse(vm.state.value.clearingLocalBrowserData)
            assertFalse(vm.state.value.clearLocalBrowserDataCompleted)
            vm.close()
        } finally {
            scope.cancel()
        }
    }

    test("Web host callback clears local data with pending/completed states and ignores duplicate triggers") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val widths = MutableStateFlow(30 to 32)
            val key = MutableStateFlow(NewLineKey.Enter)
            val gate = CompletableDeferred<Unit>()
            var invocations = 0
            var cloudWrites = 0
            val deps = object : ApplicationPreferencesDependencies {
                override val widths = widths
                override val newLineKey = key
                override fun setLeftWidth(columns: Int) = Unit
                override fun setRightWidth(columns: Int) = Unit
                override fun setNewLineKey(newLineKey: NewLineKey) { cloudWrites++ }
                override val clearLocalBrowserData: suspend () -> Unit = {
                    invocations++
                    gate.await()
                }
                override fun reportFailure(failure: Throwable) = Unit
                override fun dismissFailure() = Unit
            }
            val vm = createApplicationPreferencesViewModel(deps, scope)
            assertTrue(vm.state.value.canClearLocalBrowserData)

            vm.clearLocalBrowserData()
            assertTrue(vm.state.value.clearingLocalBrowserData)
            // Duplicate click while clearing is ignored.
            vm.clearLocalBrowserData()
            // Unrelated preference updates do not clobber in-flight clearing state.
            widths.value = 36 to 32
            val updated = vm.state.first { it.leftWidth == 36 }
            assertTrue(updated.clearingLocalBrowserData)
            assertEquals(36, updated.leftWidth)

            gate.complete(Unit)
            vm.state.first { !it.clearingLocalBrowserData && it.clearLocalBrowserDataCompleted }
            assertEquals(1, invocations)
            assertEquals(0, cloudWrites)
            assertNull(vm.state.value.clearLocalBrowserDataError)
            vm.close()
        } finally {
            scope.cancel()
        }
    }

    test("clearLocalBrowserData surfaces error on failure and stops responding after close") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            var calls = 0
            val deps = object : ApplicationPreferencesDependencies {
                override val widths = MutableStateFlow(20 to 20)
                override val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
                override fun setLeftWidth(columns: Int) = Unit
                override fun setRightWidth(columns: Int) = Unit
                override fun setNewLineKey(newLineKey: NewLineKey) = Unit
                override val clearLocalBrowserData: suspend () -> Unit = {
                    calls++
                    throw IllegalStateException("OPFS unavailable")
                }
                override fun reportFailure(failure: Throwable) = Unit
                override fun dismissFailure() = Unit
            }
            val vm = createApplicationPreferencesViewModel(deps, scope)
            vm.clearLocalBrowserData()
            val failed = vm.state.first { !it.clearingLocalBrowserData && it.clearLocalBrowserDataError != null }
            assertEquals("OPFS unavailable", failed.clearLocalBrowserDataError)
            assertFalse(failed.clearLocalBrowserDataCompleted)
            assertEquals(1, calls)

            vm.close()
            vm.clearLocalBrowserData()
            yield()
            assertEquals(1, calls)
            assertTrue(vm.state.value.closed)
        } finally {
            scope.cancel()
        }
    }
}
