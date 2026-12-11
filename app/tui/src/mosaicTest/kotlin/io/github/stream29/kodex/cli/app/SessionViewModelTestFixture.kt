package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.faketest.FakeBackendServices
import io.github.stream29.kodex.app.faketest.FakeRpcFrontendFixture
import io.github.stream29.kodex.app.faketest.startFakeRpcFrontendFixture
import io.github.stream29.kodex.app.session.contract.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path

internal class SessionViewModelTestFixture private constructor(val rpc: FakeRpcFrontendFixture) {
    private val singleton = rpc.draft()
    fun newSession(): NewSessionViewModel = singleton
    // Fake HTTP deadlines must use real time when requests contend with the frontend's background work.
    suspend fun persistedSession(name: String): PersistedSessionViewModel =
        withContext(Dispatchers.Default) { rpc.create(name) }
    suspend fun close() {
        singleton.close()
        rpc.closeAndJoin()
    }
    companion object {
        suspend fun create(
            scope: CoroutineScope,
            frontendDispatcher: CoroutineDispatcher? = null,
            seed: suspend CoroutineScope.(FakeBackendServices, Path) -> Unit = { _, _ -> },
        ): SessionViewModelTestFixture =
            SessionViewModelTestFixture(startFakeRpcFrontendFixture(scope, seed = seed, frontendDispatcher = frontendDispatcher))
    }
}
