@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.StreamingContentReader
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.CloudTurnStreaming
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal val serverLogger = KotlinLogging.logger {}

internal suspend fun <R> withCloudBackendServer(
    protocolVersion: String,
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    createClient: () -> ModelClient,
    checkAdmission: () -> Unit,
    checkRedisReady: suspend () -> Boolean,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    turnStore: RedisTurnStoreHandle,
    turnWakeupSource: TurnWakeupSource,
    enableTurnWakeupWorker: Boolean,
    enableTurnWatchdog: Boolean,
    sharedRedis: SharedRedisClient,
    turnStreaming: CloudTurnStreaming,
    streamingReader: StreamingContentReader,
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R = coroutineScope {
    val assembly = CloudBackendAssembly(
        this, protocolVersion, config, database, createClient, checkAdmission, checkRedisReady, environmentBridge,
        turnStore, turnWakeupSource, enableTurnWakeupWorker, enableTurnWatchdog, sharedRedis, turnStreaming, streamingReader,
    )
    var failure: Throwable? = null
    try {
        assembly.assemble(block)
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        assembly.close(failure)
    }
}

internal suspend fun <R> CoroutineScope.serveCloudBackend(
    start: suspend () -> CloudBackendHandle,
    stop: suspend () -> Unit,
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R {
    var primary: Throwable? = null
    try {
        return block(start())
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        try {
            withContext(NonCancellable) { stop() }
        } catch (cleanup: Throwable) {
            if (primary == null) throw cleanup else primary.addSuppressed(cleanup)
        }
    }
}
