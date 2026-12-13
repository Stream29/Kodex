@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthAttemptTerminalRetention
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.server.OAuthAttemptOwner
import io.github.stream29.kodex.rpc.server.OAuthAttemptProjection
import io.github.stream29.kodex.rpc.server.OAuthAttemptProjectionSink
import io.github.stream29.kodex.rpc.server.credentialFailure
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal const val OAuthAttemptRedisRoot: String = "kodex:oauth-attempt:v1"
private val redisOAuthLogger = KotlinLogging.logger {}

private fun redisOAuthUnavailable(reason: String, failure: Throwable? = null): BusinessRejected =
    BusinessRejected(BusinessErrorCode.UNAVAILABLE, message = reason, cause = failure?.let { credentialFailure(reason, it) })

private fun missingOAuthResult(reason: String, failure: Throwable? = null): BusinessRejected =
    BusinessRejected(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE, message = reason, cause = failure?.let { credentialFailure(reason, it) })

private val upsertOAuthAttempt = RedisLuaScript(
    """
    local key = KEYS[1]
    local ownerEpoch = ARGV[1]
    local revision = tonumber(ARGV[2])
    local isTerminal = ARGV[3]
    local stateJson = ARGV[4]
    local targetKind = ARGV[5]
    local targetDigest = ARGV[6]
    local phaseDeadlineMs = ARGV[7]
    local terminalDeadlineMs = ARGV[8]
    local ttlMs = tonumber(ARGV[9])

    if revision == nil or ttlMs == nil or ttlMs <= 0 then
        return 0
    end

    local exists = redis.call('EXISTS', key)
    if exists == 0 then
        redis.call('HSET', key,
            'ownerEpoch', ownerEpoch,
            'revision', tostring(revision),
            'terminal', isTerminal,
            'state', stateJson,
            'targetKind', targetKind,
            'targetDigest', targetDigest,
            'phaseDeadlineMs', phaseDeadlineMs,
            'terminalDeadlineMs', terminalDeadlineMs
        )
        redis.call('PEXPIRE', key, math.floor(ttlMs))
        return 1
    end

    local curEpoch = redis.call('HGET', key, 'ownerEpoch')
    if curEpoch ~= ownerEpoch then
        return 0
    end

    local curTerminal = redis.call('HGET', key, 'terminal')
    local curRevision = tonumber(redis.call('HGET', key, 'revision')) or 0

    if curTerminal == '1' then
        local curState = redis.call('HGET', key, 'state')
        if isTerminal == '1' and curState == stateJson then
            return 2
        end
        return 0
    end

    if revision <= curRevision then
        return 0
    end

    redis.call('HSET', key,
        'revision', tostring(revision),
        'terminal', isTerminal,
        'state', stateJson,
        'phaseDeadlineMs', phaseDeadlineMs,
        'terminalDeadlineMs', terminalDeadlineMs
    )
    redis.call('PEXPIRE', key, math.floor(ttlMs))
    return 1
    """.trimIndent()
)

/**
 * Redis-backed short-lived OAuth attempt projection and wake-up store.
 * Stores only sanitized phase/terminal state, owner epoch, monotonic revision, target digest,
 * and deadlines; never stores authorization URLs, callback codes, PKCE verifiers, or tokens.
 */
internal class RedisOAuthAttemptStore(
    private val redis: SharedRedisClient?,
    private val namespace: String = "default",
    pubSub: RedisPubSubBus? = null,
    private val clock: Clock = Clock.System,
    private val terminalRetention: Duration = OAuthAttemptTerminalRetention,
    private val physicalGrace: Duration = OAuthAttemptTerminalRetention,
    private val fallbackPollInterval: Duration = 5.seconds,
    private val beforePublish: suspend (OAuthAttemptProjection) -> Unit = {},
    private val awaitPublishReceipt: suspend (OAuthAttemptProjection, Long?) -> Long? = { _, receipt -> receipt },
    private val beforeRead: suspend (AttemptRef) -> Unit = {},
) : OAuthAttemptProjectionSink, AutoCloseable {
    init {
        require(namespace.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Invalid OAuth Redis namespace." }
        require(terminalRetention.isPositive() && terminalRetention.isFinite())
        require(physicalGrace.isPositive() && physicalGrace.isFinite())
        require(fallbackPollInterval.isPositive() && fallbackPollInterval.isFinite())
    }

    private val closed = AtomicBoolean(false)
    private val connectionLock = Mutex()
    private val ownedPubSub: RedisPubSubBus? = if (pubSub == null && redis != null) RedisPubSubBus(redis) else null
    private val activePubSub: RedisPubSubBus? = pubSub ?: ownedPubSub

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    private suspend fun connect(): StatefulRedisConnection<String, String> {
        check(!closed.get()) { "OAuth attempt store is closed." }
        connection?.takeIf { it.isOpen }?.let { return it }
        return connectionLock.withLock {
            check(!closed.get()) { "OAuth attempt store is closed." }
            connection?.takeIf { it.isOpen }?.let { return@withLock it }
            checkNotNull(redis) { "Redis is not configured." }.connectStrings().also { connection = it }
        }
    }

    override suspend fun publish(projection: OAuthAttemptProjection): Boolean {
        if (closed.get() || redis == null) throw redisOAuthUnavailable("OAuth Redis handoff store is closed or not configured.")
        val nowMs = clock.now().toEpochMilliseconds()
        val isTerminal = projection.state is OAuthAttemptState.Terminal
        val physicalExpiresAtMs = if (isTerminal) {
            projection.terminalDeadlineMs ?: (nowMs + terminalRetention.inWholeMilliseconds)
        } else {
            projection.phaseDeadlineMs + physicalGrace.inWholeMilliseconds
        }
        val ttlMs = physicalExpiresAtMs - nowMs
        if (ttlMs <= 0L) return false

        val (targetKind, targetDigest) = oauthTargetKindAndDigest(projection.target)
        val stateJson = BusinessJson.encode(OAuthAttemptState.serializer(), projection.state)
        val receipt = try {
            beforePublish(projection)
            withTimeoutOrNull(2.seconds) {
                val raw = connect().evalLuaScript<String, String, Long>(
                    upsertOAuthAttempt,
                    ScriptOutputType.INTEGER,
                    arrayOf(attemptKey(projection.ref)),
                    arrayOf(
                        projection.ownerEpoch,
                        projection.revision.toString(),
                        if (isTerminal) "1" else "0",
                        stateJson,
                        targetKind,
                        targetDigest,
                        projection.phaseDeadlineMs.toString(),
                        projection.terminalDeadlineMs?.toString().orEmpty(),
                        ttlMs.toString(),
                    ),
                )
                awaitPublishReceipt(projection, raw)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw redisOAuthUnavailable("Writing OAuth handoff to Redis", failure)
        }
        if (receipt == null) throw redisOAuthUnavailable("No Redis OAuth handoff write receipt within 2 seconds; write outcome unknown.")
        if (receipt == 1L) {
            try {
                val notified = withTimeoutOrNull(1.seconds) {
                    connect().async()
                        .publish(notifyChannel(projection.ref), "${projection.ownerEpoch}:${projection.revision}")
                        .awaitRedisCancellable()
                }
                if (notified == null) redisOAuthLogger.warn { "Redis OAuth wakeup timed out after commit; readers will poll." }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Pub/Sub is a non-authoritative wakeup hint; readers poll on fallback.
                redisOAuthLogger.warn(credentialFailure("Publishing Redis OAuth wakeup", failure)) { "Handoff committed; readers will poll." }
            }
        }
        return receipt == 1L || receipt == 2L
    }

    suspend fun read(ref: AttemptRef, owner: OAuthAttemptOwner, expectedTarget: OAuthTarget? = null): OAuthAttemptState {
        if (closed.get() || redis == null) throw redisOAuthUnavailable("OAuth Redis handoff store is closed or not configured.")
        val fields = try {
            beforeRead(ref)
            withTimeoutOrNull(2.seconds) {
                connect().async().hgetall(attemptKey(ref)).awaitRedisCancellable()
            } ?: throw redisOAuthUnavailable("Reading OAuth handoff from Redis timed out after 2 seconds.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            throw rejected
        } catch (failure: Exception) {
            throw redisOAuthUnavailable("Reading OAuth handoff from Redis", failure)
        }

        val nowMs = clock.now().toEpochMilliseconds()
        if (fields.isEmpty()) {
            val local = owner.lookupLocal(ref)
            if (local != null && local.state is OAuthAttemptState.Terminal) {
                expectedTarget?.let {
                    val (kind, digest) = oauthTargetKindAndDigest(local.target)
                    requireResumeTarget(it, kind, digest)
                }
                val deadline = local.terminalDeadlineMs ?: 0L
                if (nowMs > deadline) {
                    throw missingOAuthResult("Local OAuth result retention deadline elapsed.")
                }
                if (!publish(local)) {
                    throw redisOAuthUnavailable("Redis did not accept the local terminal OAuth handoff.")
                }
                return local.state
            }
            throw missingOAuthResult("No Redis handoff or retained local result for this OAuth attempt.")
        }
        expectedTarget?.let { requireResumeTarget(it, fields["targetKind"], fields["targetDigest"]) }

        val ownerEpoch = fields["ownerEpoch"]
            ?: throw missingOAuthResult("Redis OAuth handoff has no ownerEpoch.")
        val isTerminal = fields["terminal"] == "1"
        val stateJson = fields["state"]
            ?: throw missingOAuthResult("Redis OAuth handoff has no state.")
        val state = try {
            BusinessJson.decode(OAuthAttemptState.serializer(), stateJson)
        } catch (failure: Exception) {
            throw missingOAuthResult("Decoding Redis OAuth handoff state", failure)
        }
        val phaseDeadlineMs = fields["phaseDeadlineMs"]?.toLongOrNull()
            ?: throw missingOAuthResult("Missing or invalid phaseDeadlineMs in Redis OAuth handoff.")
        val terminalDeadlineMs = fields["terminalDeadlineMs"]?.takeIf { it.isNotBlank() }?.toLongOrNull()

        if (isTerminal) {
            if (terminalDeadlineMs == null) throw missingOAuthResult("Missing or invalid terminalDeadlineMs in Redis OAuth handoff.")
            if (nowMs > terminalDeadlineMs) {
                throw missingOAuthResult("Redis OAuth terminal result retention deadline elapsed.")
            }
            return state
        }

        // Non-terminal in Redis: check if the surviving owner already determined a terminal state.
        if (ownerEpoch == owner.ownerEpoch) {
            val local = owner.lookupLocal(ref)
            if (local != null && local.state is OAuthAttemptState.Terminal) {
                val deadline = local.terminalDeadlineMs ?: 0L
                if (nowMs > deadline) {
                    throw missingOAuthResult("Local OAuth result retention deadline elapsed.")
                }
                if (!publish(local)) {
                    throw redisOAuthUnavailable("Redis did not accept the local terminal OAuth handoff.")
                }
                return local.state
            }
        }

        val ownerAlive = ownerEpoch == owner.ownerEpoch && owner.isOwnerAndAttemptActive(ref)
        val retentionCutoffMs = phaseDeadlineMs + terminalRetention.inWholeMilliseconds
        if (!ownerAlive || nowMs > phaseDeadlineMs) {
            if (nowMs > retentionCutoffMs) {
                throw missingOAuthResult("OAuth attempt owner or phase expired and result retention deadline elapsed.")
            }
            return OAuthAttemptState.OutcomeUnknown
        }

        return state
    }

    fun observe(ref: AttemptRef, owner: OAuthAttemptOwner): Flow<OAuthAttemptState> = flow {
        val bus = activePubSub ?: throw redisOAuthUnavailable("OAuth Redis Pub/Sub is not configured.")
        if (closed.get() || redis == null) throw redisOAuthUnavailable("OAuth Redis handoff store is closed or not configured.")
        try {
            bus.withSubscription(notifyChannel(ref)) { wakeups ->
                var lastEmitted: OAuthAttemptState? = null
                suspend fun pollAndEmit(): Boolean {
                    val current = read(ref, owner)
                    if (current != lastEmitted) {
                        emit(current)
                        lastEmitted = current
                    }
                    return current is OAuthAttemptState.Terminal
                }
                if (pollAndEmit()) return@withSubscription
                while (true) {
                    val waitMs = fallbackPollInterval.inWholeMilliseconds.coerceAtLeast(25L)
                    select {
                        wakeups.onReceiveCatching { result ->
                            if (result.isClosed) {
                                throw redisOAuthUnavailable("Redis OAuth wakeup channel closed.", result.exceptionOrNull())
                            }
                        }
                        onTimeout(waitMs) {}
                    }
                    if (pollAndEmit()) break
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            throw rejected
        } catch (failure: Exception) {
            throw redisOAuthUnavailable("Observing Redis OAuth handoffs", failure)
        }
    }

    internal fun attemptKey(ref: AttemptRef): String = "$OAuthAttemptRedisRoot:$namespace:attempt:${ref.value}"

    internal fun notifyChannel(ref: AttemptRef): String = "$OAuthAttemptRedisRoot:$namespace:notify:${ref.value}"

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { ownedPubSub?.close() }.onFailure {
            redisOAuthLogger.warn(credentialFailure("Closing OAuth Redis Pub/Sub", it)) { "OAuth Pub/Sub close failed." }
        }
        connection?.let { conn ->
            connection = null
            runCatching { conn.closeAsync().whenComplete { _, failure ->
                if (failure != null) redisOAuthLogger.warn(credentialFailure("Closing OAuth Redis connection", failure)) { "Redis close failed." }
            } }.onFailure {
                redisOAuthLogger.warn(credentialFailure("Starting OAuth Redis connection close", it)) { "Redis close failed." }
            }
        }
    }
}

private fun requireResumeTarget(expected: OAuthTarget, kind: String?, digest: String?) {
    val (expectedKind, expectedDigest) = oauthTargetKindAndDigest(expected)
    if (kind != expectedKind || digest != expectedDigest) {
        rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "OAuth cursor does not match the original attempt.")
    }
}

internal fun oauthTargetKindAndDigest(target: OAuthTarget): Pair<String, String> {
    val (kind, raw) = when (target) {
        is OAuthTarget.OpenAi -> when (val inner = target.target) {
            // The optional creation label is not part of the public continuation target.
            is OpenAiOAuthTarget.CreateNew -> "openai" to "openai:create"
            is OpenAiOAuthTarget.Relogin -> "openai" to "openai:relogin:${inner.credentialId}"
        }
        is OAuthTarget.Mcp -> "mcp" to "mcp:${target.serverName}"
    }
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.encodeToByteArray()))
    return kind to digest
}
