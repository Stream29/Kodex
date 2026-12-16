@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HttpOAuthTest {
    private val ref = AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")
    private val secretUrl = "https://login.example.invalid/authorize?state=secret-state-xyz&code=secret-code-xyz"
    private val secretRedirect = OAuthChallenge.BrowserRedirect(secretUrl)
    private val deviceCode = OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "SECRET-USER-CODE")
    private val target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew())

    @Test
    fun startObserveCommitCompletesAndReleaseIsNoOpAfterTerminal() = runTest {
        val fake = FakeOAuthAttemptBusiness(
            onStart = { OAuthAttemptStarted(ref, deviceCode) },
            onObserve = { flowOf(OAuthAttemptState.WaitingForCallback, OAuthAttemptState.Processing, OAuthAttemptState.Committed) },
        )
        val attempt = startHttpOAuth(fake, target, this)
        assertEquals(deviceCode, attempt.challenge)
        attempt.awaitCompletion()
        attempt.release()
        attempt.cancel()
        runCurrent()
        assertEquals(1, fake.starts)
        assertEquals(0, fake.releases)
        assertEquals(0, fake.cancels)
    }

    @Test
    fun alreadyCancelledScopeNeverStartsAttempt() = runTest {
        val dead = SupervisorJob().also { it.cancel() }
        val fake = FakeOAuthAttemptBusiness(onStart = { error("must not start") })
        assertFailsWith<CancellationException> {
            startHttpOAuth(fake, target, CoroutineScope(coroutineContext + dead))
        }
        assertEquals(0, fake.starts)
    }

    @Test
    fun cancellingWaiterReleasesPendingWithoutExplicitCancel() = runTest {
        val released = CompletableDeferred<AttemptRef>()
        val fake = FakeOAuthAttemptBusiness(
            onStart = { OAuthAttemptStarted(ref, secretRedirect) },
            onObserve = { flow { emit(OAuthAttemptState.WaitingForCallback); awaitCancellation() } },
            onRelease = { released.complete(it) },
            onCancel = { error("implicit cancel must not be called") },
        )
        val attempt = startHttpOAuth(fake, target, this)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { attempt.awaitCompletion() }
        runCurrent()
        waiter.cancelAndJoin()
        assertEquals(ref, released.await())
        assertEquals(1, fake.releases)
        assertEquals(0, fake.cancels)
    }

    @Test
    fun explicitCancelSendsExactRefAndSkipsPendingRelease() = runTest {
        val cancelled = CompletableDeferred<AttemptRef>()
        val gate = CompletableDeferred<Unit>()
        val fake = FakeOAuthAttemptBusiness(
            onStart = { OAuthAttemptStarted(ref, secretRedirect) },
            onObserve = { flow { emit(OAuthAttemptState.Processing); awaitCancellation() } },
            onRelease = { error("release must not run after explicit cancel") },
            onCancel = { cancelled.complete(it); gate.await() },
        )
        val attempt = startHttpOAuth(fake, target, this)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { attempt.awaitCompletion() }
        runCurrent()
        attempt.cancel()
        attempt.release()
        runCurrent()
        assertEquals(ref, cancelled.await())
        assertEquals(0, fake.releases)
        gate.complete(Unit)
        assertFailsWith<CancellationException> { waiter.await() }
        assertEquals(0, fake.releases)
        assertEquals(1, fake.cancels)
    }

    @Test
    fun terminalFailuresNeverLeakSecretsAndDoNotRetry() = runTest {
        for (state in listOf(
            OAuthAttemptState.Cancelled,
            OAuthAttemptState.Expired,
            OAuthAttemptState.Failed(OAuthAttemptFailureReason.ExchangeFailed),
            OAuthAttemptState.OutcomeUnknown,
        )) {
            val fake = FakeOAuthAttemptBusiness(
                onStart = { OAuthAttemptStarted(ref, secretRedirect) },
                onObserve = { flowOf(state) },
                onRelease = { error("terminal must not release") },
                onCancel = { error("terminal must not cancel") },
            )
            val attempt = startHttpOAuth(fake, target, this)
            val failure = assertFailsWith<Throwable> { attempt.awaitCompletion() }
            if (state != OAuthAttemptState.Cancelled) assertIsIllegalState(failure) else assertTrue(failure is CancellationException)
            assertNoSecrets(failure)
            assertEquals(1, fake.starts)
            assertEquals(0, fake.releases)
            assertEquals(0, fake.cancels)
        }
    }

    private fun assertIsIllegalState(failure: Throwable) {
        assertTrue(failure is IllegalStateException, "Expected IllegalStateException, got $failure")
    }

    @Test
    fun sanitizedErrorsCoverStartBusyAnd410TerminalWithoutSecrets() = runTest {
        val startFailed = FakeOAuthAttemptBusiness(
            onStart = { throw IllegalStateException("Upstream connection refused: Bearer secret-token-leak at $secretUrl") },
        )
        val startError = assertFailsWith<IllegalStateException> { startHttpOAuth(startFailed, target, this) }
        assertEquals(1, startFailed.starts)
        assertNoSecrets(startError)
        assertFalse("secret-token-leak" in startError.message.orEmpty())
        assertTrue("Upstream connection refused" in startError.message.orEmpty())

        val busy = FakeOAuthAttemptBusiness(
            onStart = {
                throw BusinessCallException(
                    BusinessCallFailure.Reported(BusinessError(BusinessErrorCode.OAUTH_BUSY, "req-1")),
                )
            },
        )
        val busyError = assertFailsWith<IllegalStateException> { startHttpOAuth(busy, target, this) }
        assertTrue(busyError.message!!.contains("already in progress"))
        assertTrue("req-1" in busyError.message.orEmpty())
        assertNoSecrets(busyError)

        val gone = FakeOAuthAttemptBusiness(
            onStart = { OAuthAttemptStarted(ref, deviceCode) },
            onObserve = {
                flow {
                    throw BusinessCallException(
                        BusinessCallFailure.Reported(
                            BusinessError(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE, "req-2"),
                        ),
                    )
                }
            },
            onRelease = { error("410 must not release") },
        )
        val goneAttempt = startHttpOAuth(gone, target, this)
        val goneError = assertFailsWith<IllegalStateException> { goneAttempt.awaitCompletion() }
        assertNoSecrets(goneError)
        assertTrue("OAUTH_RESULT_UNAVAILABLE" in goneError.message.orEmpty())
        assertTrue("req-2" in goneError.message.orEmpty())
        assertEquals(0, gone.releases)
    }

    @Test
    fun nonTerminalStreamEndIsNotSuccessAndDoesNotReadBack() = runTest {
        val fake = FakeOAuthAttemptBusiness(
            onStart = { OAuthAttemptStarted(ref, deviceCode) },
            onObserve = { flowOf(OAuthAttemptState.WaitingForCallback) },
        )
        val attempt = startHttpOAuth(fake, target, this)
        assertFailsWith<IllegalStateException> { attempt.awaitCompletion() }
        assertEquals(0, fake.gets)
    }

    private fun assertNoSecrets(failure: Throwable) {
        assertNull(failure.cause)
        val text = failure.toString()
        assertFalse(ref.value in text)
        assertFalse("secret-state-xyz" in text)
        assertFalse("secret-code-xyz" in text)
        assertFalse("login.example.invalid" in text)
        assertFalse("SECRET-USER-CODE" in text)
    }

    private class FakeOAuthAttemptBusiness(
        private val onStart: suspend (OAuthTarget) -> OAuthAttemptStarted,
        private val onGet: suspend (AttemptRef) -> OAuthAttemptState = { error("unexpected get") },
        private val onObserve: (AttemptRef) -> Flow<OAuthAttemptState> = { error("unexpected observe") },
        private val onRelease: suspend (AttemptRef) -> Unit = {},
        private val onCancel: suspend (AttemptRef) -> Unit = {},
    ) : OAuthAttemptBusiness {
        var starts = 0
        var gets = 0
        var releases = 0
        var cancels = 0

        override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted {
            starts++
            return onStart(target)
        }

        override suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState {
            gets++
            return onGet(ref)
        }

        override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> = onObserve(ref)

        override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) {
            releases++
            onRelease(ref)
        }

        override suspend fun cancelOAuthAttempt(ref: AttemptRef) {
            cancels++
            onCancel(ref)
        }
    }
}
