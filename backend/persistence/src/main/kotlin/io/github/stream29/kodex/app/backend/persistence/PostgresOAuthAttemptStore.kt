package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import io.github.stream29.kodex.auth.isLoopbackHost
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.mcp.contract.McpLogin
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.contract.loginIdentity
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.provider.OAuthAttemptStore
import io.github.stream29.kodex.provider.OAuthWriteBinding
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptDeviceCodeWait
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptMaxActive
import io.github.stream29.kodex.rpc.models.OAuthAttemptPrepareAndWait
import io.github.stream29.kodex.rpc.models.OAuthAttemptProcessing
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthAttemptTerminalRetention
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.http.Url
import java.security.SecureRandom
import java.sql.Array as SqlArray
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

public const val CloudMcpOAuthCallbackPath: String = "/oauth/mcp/callback"
private const val interactive = "attempt_id NOT LIKE 'refresh:%'"
private const val live = "$interactive AND status IN ('PENDING','EXCHANGING') AND expires_at > clock_timestamp()"
internal const val oauthOwnerSql: String = "owner_kind=? AND tenant_id=? AND user_id IS NOT DISTINCT FROM ?"
internal val ResourceOwner.oauthArgs: Array<String?> get() = arrayOf(dbKind, dbTenantId, dbUserId)
// v21 only had personal attempts; their migrated user_id is the original initiator.
private const val initiator = "COALESCE(context_json::jsonb->>'initiator', user_id)"
private const val ownAttempt = "$oauthOwnerSql AND $initiator=?"
private const val clearedContext = "jsonb_build_object('initiator', COALESCE(a.context_json::jsonb->>'initiator', a.user_id))::text"
private const val MaxPgSafeEpochSeconds: Long = 253_402_300_799L
private const val MinPgSafeEpochSeconds: Long = -62_135_596_800L
private val retention = OAuthAttemptTerminalRetention.inWholeSeconds
private val random = SecureRandom()
private val oauthAttemptLogger = KotlinLogging.logger {}

/** Resolution of the backend's authoritative MCP OAuth browser callback URI. */
public sealed interface McpOAuthRedirectUriResolution {
    public data class Ready(public val uri: String) : McpOAuthRedirectUriResolution
    public data object NotReady : McpOAuthRedirectUriResolution
    public data class Invalid(public val reason: String) : McpOAuthRedirectUriResolution
}

/** Formats a bound `(scheme, host, port)` tuple into a canonical backend base URL (handling IPv6 literals and default ports). */
public fun formatBoundBackendBaseUrl(scheme: String, host: String, port: Int): String {
    val normalizedScheme = scheme.trim().lowercase()
    require(normalizedScheme == "http" || normalizedScheme == "https") {
        "Backend URL scheme must be 'http' or 'https'."
    }
    val trimmedHost = host.trim()
    require(trimmedHost.isNotEmpty()) { "Backend bind host must not be blank." }
    require(port in 1..65535) { "Backend bind port must be in 1..65535." }
    val formattedHost = if (':' in trimmedHost && !trimmedHost.startsWith("[")) "[$trimmedHost]" else trimmedHost
    return parseNormalizedBackendEndpoint("$normalizedScheme://$formattedHost:$port").httpBaseUrl
}

/**
 * Derives and validates the backend's authoritative MCP OAuth callback URI from [backendBaseUrl].
 * Preserves explicit path prefixes, normalizes default ports and IPv6 hosts, and enforces HTTPS or loopback HTTP.
 */
public fun resolveMcpOAuthRedirectUri(backendBaseUrl: String?): McpOAuthRedirectUriResolution {
    if (backendBaseUrl.isNullOrBlank()) return McpOAuthRedirectUriResolution.NotReady
    val trimmed = backendBaseUrl.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
        return McpOAuthRedirectUriResolution.Invalid(
            "MCP OAuth backend base URL '$trimmed' must use http:// or https://.",
        )
    }
    val normalized = try {
        parseNormalizedBackendEndpoint(trimmed)
    } catch (failure: IllegalArgumentException) {
        return McpOAuthRedirectUriResolution.Invalid(
            failure.message ?: "Invalid backend base URL for MCP OAuth callback.",
        )
    }
    val candidate = normalized.httpBaseUrl + CloudMcpOAuthCallbackPath
    val uri = try {
        Url(candidate)
    } catch (failure: Exception) {
        return McpOAuthRedirectUriResolution.Invalid(
            "Invalid MCP OAuth callback URI '$candidate': ${failure.message ?: failure.javaClass.simpleName}.",
        )
    }
    if (uri.host.isBlank() || uri.user != null || uri.password != null ||
        !uri.parameters.isEmpty() || uri.fragment.isNotEmpty()
    ) {
        return McpOAuthRedirectUriResolution.Invalid(
            "MCP OAuth callback URI '$candidate' must not contain credentials, query parameters, or fragments.",
        )
    }
    val allowed = uri.protocol.name == "https" || (uri.protocol.name == "http" && isLoopbackHost(uri.host))
    if (!allowed) {
        return McpOAuthRedirectUriResolution.Invalid(
            "MCP OAuth callback URI '$candidate' must use HTTPS or a loopback HTTP host; configure --public-base-url with an HTTPS URL.",
        )
    }
    return McpOAuthRedirectUriResolution.Ready(candidate)
}

internal fun oauthAttemptChannel(namespace: String, ref: AttemptRef): String =
    "kodex:oauth:$namespace:${ref.value}"

internal fun mcpOAuthLiveChannel(namespace: String): String =
    "kodex:oauth:$namespace:mcp-live"

internal suspend fun publishOAuthAttemptChanged(
    redis: SharedRedisClient?,
    namespace: String,
    refs: Collection<AttemptRef>,
) {
    if (redis == null || refs.isEmpty()) return
    withContext(NonCancellable) {
        for (ref in refs) {
            try {
                val delivered = withTimeoutOrNull(1500L) {
                    redis.connectStrings().async()
                        .publish(oauthAttemptChannel(namespace, ref), "changed")
                        .awaitRedisCancellable()
                }
                if (delivered == null) oauthAttemptLogger.warn { "OAuth attempt wakeup timed out after commit." }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                oauthAttemptLogger.warn {
                    "OAuth attempt wakeup failed after commit: ${failure.javaClass.simpleName}"
                }
            }
        }
    }
}

internal suspend fun publishMcpOAuthLiveChanged(
    redis: SharedRedisClient?,
    namespace: String,
) {
    if (redis == null) return
    withContext(NonCancellable) {
        try {
            val delivered = withTimeoutOrNull(1500L) {
                redis.connectStrings().async()
                    .publish(mcpOAuthLiveChannel(namespace), "changed")
                    .awaitRedisCancellable()
            }
            if (delivered == null) oauthAttemptLogger.warn { "MCP authorizing wakeup timed out after commit." }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            oauthAttemptLogger.warn {
                "MCP authorizing wakeup failed after commit: ${failure.javaClass.simpleName}"
            }
        }
    }
}

private data class DevicePollClaim(
    val challenge: OpenAiDeviceCodeChallenge,
    val updatedAt: OffsetDateTime,
    val nextPollAt: OffsetDateTime,
)

internal inline fun <T> JdbcTransaction.statement(sql: String, vararg args: Any?, block: (PreparedStatement) -> T): T =
    (connection.connection as Connection).prepareStatement(sql).use { stmt ->
        args.forEachIndexed { i, value ->
            if (value is SqlArray) stmt.setArray(i + 1, value) else stmt.setObject(i + 1, value)
        }
        block(stmt)
    }

internal fun JdbcTransaction.oauthBusy(owner: ResourceOwner, target: OAuthTarget): Boolean = statement(
    "SELECT 1 FROM cloud_oauth_attempts WHERE $oauthOwnerSql AND $live AND target_json=?",
    *owner.oauthArgs, Json.encodeToString(target),
) { it.executeQuery().use { rows -> rows.next() } }

internal fun JdbcTransaction.cancelLiveInteractiveAttempts(
    targets: Collection<OAuthTarget>,
    owner: ResourceOwner,
): List<AttemptRef> {
    if (targets.isEmpty()) return emptyList()
    val encodedTargets = targets.map { Json.encodeToString(it) }.distinct().sorted().toTypedArray()
    val cancelledJson = Json.encodeToString<OAuthAttemptState>(OAuthAttemptState.Cancelled)
    val jdbc = connection.connection as Connection
    val targetArray = jdbc.createArrayOf("text", encodedTargets)
    return try {
        statement(
            """WITH locked AS (
                   SELECT attempt_id, expires_at FROM cloud_oauth_attempts
                   WHERE $oauthOwnerSql AND $live AND target_json = ANY(?)
                   ORDER BY attempt_id FOR UPDATE
               )
               UPDATE cloud_oauth_attempts AS a
               SET status = 'CANCELLED', result_json = ?, context_json = $clearedContext, state = NULL,
                   next_poll_at = NULL, updated_at = clock_timestamp(), expires_at = clock_timestamp()
               FROM locked
               WHERE a.attempt_id = locked.attempt_id AND locked.expires_at > clock_timestamp()
               RETURNING a.attempt_id""",
            *owner.oauthArgs, targetArray,
            cancelledJson,
        ) { stmt ->
            stmt.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(AttemptRef(rows.getString(1)))
                }
            }
        }
    } finally {
        runCatching { targetArray.free() }
    }
}

private fun JdbcTransaction.finish(
    caller: UserContext, owner: ResourceOwner,
    ref: AttemptRef, from: String, status: String, result: OAuthAttemptState.Terminal,
): OAuthTarget? = statement(
    """WITH locked AS (
           SELECT attempt_id, expires_at FROM cloud_oauth_attempts
           WHERE $ownAttempt AND attempt_id=? AND $interactive AND status IN ($from) FOR UPDATE
       )
       UPDATE cloud_oauth_attempts AS a SET status=?, result_json=?, context_json=$clearedContext, state=NULL,
       next_poll_at=NULL, updated_at=clock_timestamp(), expires_at=clock_timestamp()
       FROM locked WHERE a.attempt_id=locked.attempt_id AND locked.expires_at > clock_timestamp()
       RETURNING a.target_json""",
    *owner.oauthArgs, caller.userId.value, ref.value, status, Json.encodeToString<OAuthAttemptState>(result),
) { stmt ->
    stmt.executeQuery().use { rows ->
        if (rows.next()) Json.decodeFromString<OAuthTarget>(rows.getString(1)) else null
    }
}

/** Invoked by the successful credential write, before that same transaction commits. */
internal class OAuthCommit(
    val caller: UserContext,
    val owner: ResourceOwner,
    val target: OAuthTarget,
    private val ref: AttemptRef,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OAuthCommit>
    val binding = OAuthWriteBinding(caller, owner, target)
    val mcp: Boolean get() = target is OAuthTarget.Mcp

    var writeAttempted = false
        private set

    fun complete(tx: JdbcTransaction) {
        writeAttempted = true
        tx.requireResourceWrite(caller, owner)
        check(tx.finish(caller, owner, ref, "'EXCHANGING'", "COMMITTED", OAuthAttemptState.Committed) == target) {
            "Authorization is no longer current."
        }
    }
}

/**
 * Replica-shared read-only observer of live interactive MCP OAuth attempts in PostgreSQL.
 * Never reads `context_json` or `state`; all updates come from serialized PG batch reads.
 */
public class PostgresMcpAuthorizingObserver private constructor(
    private val database: PostgresDatabase,
    private val redis: SharedRedisClient,
    private val namespace: String,
    initial: Snapshot,
) {
    private data class Snapshot(
        val serverIds: Set<String>,
        val nextExpiryDelayMs: Long?,
    )

    private val channel = mcpOAuthLiveChannel(namespace)
    private val refreshMutex = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val mutableActiveServers = MutableStateFlow(initial.serverIds)

    public val activeServers: StateFlow<Set<String>> = mutableActiveServers.asStateFlow()

    public suspend fun refresh(): Set<String> = refreshSnapshot().serverIds

    public suspend fun notifyChanged() {
        withContext(NonCancellable) {
            wake.trySend(Unit)
            publishMcpOAuthLiveChanged(redis, namespace)
        }
    }

    public suspend fun observe() {
        coroutineScope {
            val subscription = launch {
                while (isActive) {
                    try {
                        redis.bus.withSubscription(channel, capacity = 1) { events ->
                            // Cover the window between open() and wire SUBSCRIBE confirmation.
                            wake.trySend(Unit)
                            for (event in events) {
                                when (event) {
                                    is RedisPubSubEvent.Message,
                                    RedisPubSubEvent.Reconnected,
                                    -> wake.trySend(Unit)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        oauthAttemptLogger.warn {
                            "MCP authorizing subscription interrupted: ${failure.javaClass.simpleName}"
                        }
                    }
                    delay(1_000L)
                }
            }
            try {
                var backoffMs = 1_000L
                while (isActive) {
                    val waitMs = try {
                        val snapshot = refreshSnapshot()
                        backoffMs = 1_000L
                        minOf(30_000L, snapshot.nextExpiryDelayMs ?: 30_000L)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: StorageHandoff) {
                        break
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        oauthAttemptLogger.warn {
                            "MCP authorizing refresh failed (${failure.javaClass.simpleName}); retrying in ${backoffMs}ms."
                        }
                        val retryDelay = backoffMs
                        backoffMs = minOf(backoffMs * 2L, 30_000L)
                        retryDelay
                    }
                    withTimeoutOrNull(waitMs) { wake.receive() }
                }
            } finally {
                subscription.cancel()
            }
        }
    }

    private suspend fun refreshSnapshot(): Snapshot = refreshMutex.withLock {
        val snapshot = readLiveMcpSnapshot(database)
        mutableActiveServers.value = snapshot.serverIds
        snapshot
    }

    public companion object {
        public suspend fun open(
            database: PostgresDatabase,
            redis: SharedRedisClient,
            namespace: String,
        ): PostgresMcpAuthorizingObserver =
            PostgresMcpAuthorizingObserver(
                database = database,
                redis = redis,
                namespace = namespace,
                initial = readLiveMcpSnapshot(database),
            )

        private suspend fun readLiveMcpSnapshot(database: PostgresDatabase): Snapshot = database.suspendTransaction {
            statement(
                """SELECT m.server_id, EXTRACT(EPOCH FROM (a.expires_at - clock_timestamp()))
                   FROM cloud_oauth_attempts a JOIN cloud_mcp_servers m
                     ON m.tenant_id=a.tenant_id AND m.owner_kind=a.owner_kind
                    AND m.user_id IS NOT DISTINCT FROM a.user_id AND m.name=a.target_json::jsonb->>'serverName'
                   WHERE $live AND a.target_json::jsonb->>'type'='mcp'""",
            ) { stmt ->
                stmt.executeQuery().use { rows ->
                    val ids = linkedSetOf<String>()
                    var minRemainingMs: Long? = null
                    while (rows.next()) {
                        ids += rows.getString(1)
                        val remainingSec = rows.getDouble(2)
                        val delayMs = ceil(remainingSec * 1000.0).toLong().coerceAtLeast(50L)
                        minRemainingMs = minRemainingMs?.let { minOf(it, delayMs) } ?: delayMs
                    }
                    Snapshot(ids.toSet(), minRemainingMs)
                }
            }
        }
    }
}

public class PostgresOAuthAttemptStore(
    private val database: PostgresDatabase,
    private val oauth: ProviderOAuth,
    private val mcpLogin: McpLogin,
    private val backendBaseUrl: () -> String?,
    private val redis: SharedRedisClient,
    private val namespace: String,
    private val checkAdmission: () -> Unit,
    private val onMcpLiveChanged: suspend () -> Unit = { publishMcpOAuthLiveChanged(redis, namespace) },
) : OAuthAttemptStore, AutoCloseable {
    private val stopped = Job()

    init { oauth.attempts = this }

    override fun close() {
        if (oauth.attempts === this) oauth.attempts = null
        stopped.complete()
    }

    private suspend fun changed(ref: AttemptRef) {
        publishOAuthAttemptChanged(redis, namespace, listOf(ref))
    }

    override suspend fun isBusy(caller: UserContext, owner: ResourceOwner, target: OAuthTarget): Boolean = database.suspendTransaction {
        requireResourceWrite(caller, owner)
        oauthBusy(owner, target)
    }

    override fun ensureAdmission(): Unit = checkAdmission()

    override suspend fun start(caller: UserContext, owner: ResourceOwner, target: OAuthTarget): OAuthAttemptStarted {
        val serverId = database.suspendTransaction {
            requireResourceWrite(caller, owner)
            if (target is OAuthTarget.Mcp) requireMcpServer(owner, target.serverName).serverId else null
        }
        val ref = AttemptRef(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes)))
        val targetJson = Json.encodeToString(target)
        val challenge: OAuthChallenge
        val context: String
        val state: String?
        val pollSeconds: Long?
        var preparedMcpContext: McpOAuthPendingContext? = null
        when (target) {
            is OAuthTarget.OpenAi -> {
                val device = oauth.prepareOpenAiDeviceCode(caller, owner, target)
                challenge = OAuthChallenge.DeviceCode(device.verificationUrl, device.userCode)
                context = Json.encodeToString(device)
                state = null
                pollSeconds = device.intervalSeconds
            }
            is OAuthTarget.Mcp -> {
                val redirect = when (val resolved = resolveMcpOAuthRedirectUri(backendBaseUrl())) {
                    is McpOAuthRedirectUriResolution.Ready -> resolved.uri
                    McpOAuthRedirectUriResolution.NotReady ->
                        rejectBusiness(BusinessErrorCode.UNAVAILABLE, "MCP OAuth callback URL is not ready yet.")
                    is McpOAuthRedirectUriResolution.Invalid ->
                        rejectBusiness(BusinessErrorCode.INVALID_OAUTH_TARGET, resolved.reason)
                }
                val access = McpWrite(caller, owner, checkNotNull(serverId), target.serverName)
                val prepareHandoff = StorageHandoffObserver()
                val login = try {
                    withContext(access + prepareHandoff) { mcpLogin.prepareMcp(access.serverId, redirect) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (handoff: StorageHandoff) {
                    throw handoff
                } catch (failure: Throwable) {
                    if (prepareHandoff.observed) throw StorageHandoff()
                    throw failure
                }
                if (prepareHandoff.observed) throw StorageHandoff()
                val url = Url(login.authorizationUrl)
                require(login.authorizationUrl.encodeToByteArray().size <= 16_384)
                require(url.parameters.getAll("state") == listOf(login.state) && login.state.isNotBlank())
                require(url.parameters.getAll("redirect_uri") == listOf(redirect))
                require(url.protocol.name in setOf("https", "http") && url.user == null && url.password == null && url.fragment.isEmpty())
                challenge = OAuthChallenge.BrowserRedirect(login.authorizationUrl)
                context = Json.encodeToString(login.context)
                state = login.state
                pollSeconds = null
                preparedMcpContext = login.context
            }
        }
        val wait = if (state == null) OAuthAttemptDeviceCodeWait else OAuthAttemptPrepareAndWait
        database.suspendTransaction {
            // Membership -> resource -> admission lock -> attempt. Never hold a lock across network I/O.
            requireResourceWrite(caller, owner)
            when (target) {
                is OAuthTarget.OpenAi -> {
                    val relogin = target.target as? OpenAiOAuthTarget.Relogin
                    if (relogin != null && !lockChatGptOAuthProvider(relogin.credentialId, owner)) {
                        throw globalRejection(
                            BusinessErrorCode.CREDENTIAL_NOT_FOUND,
                            "ChatGPT OAuth provider '${relogin.credentialId}' does not exist.",
                        )
                    }
                }
                is OAuthTarget.Mcp -> {
                    val pending = checkNotNull(preparedMcpContext)
                    val row = requireMcpServer(owner, target.serverName)
                    val server = row.http
                    require(
                        row.serverId == serverId && server != null &&
                            server.url == pending.serverUrl &&
                            server.oauth?.loginIdentity() == pending.oauth.loginIdentity(),
                    ) {
                        "MCP server '${target.serverName}' changed during authorization."
                    }
                }
            }
            // Serialize admission only, never network I/O or the user's wait.
            statement("SELECT pg_advisory_xact_lock(hashtext('cloud_oauth_attempts'), hashtext(?))", Json.encodeToString(owner)) { it.execute() }
            statement(
                "DELETE FROM cloud_oauth_attempts WHERE $oauthOwnerSql AND $interactive AND expires_at <= clock_timestamp() - interval '$retention seconds'",
                *owner.oauthArgs,
            ) {
                it.executeUpdate()
            }
            statement("SELECT count(*), bool_or(target_json=?) FROM cloud_oauth_attempts WHERE $oauthOwnerSql AND $live", targetJson, *owner.oauthArgs) {
                it.executeQuery().use { rows ->
                    rows.next()
                    if (rows.getInt(1) >= OAuthAttemptMaxActive || rows.getBoolean(2)) {
                        rejectBusiness(BusinessErrorCode.OAUTH_BUSY)
                    }
                }
            }
            statement(
                """INSERT INTO cloud_oauth_attempts
                   (owner_kind, tenant_id, user_id, attempt_id, state, target_json, context_json, status, next_poll_at, expires_at, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?, (?::jsonb || jsonb_build_object('initiator', ?::text))::text,
                           'PENDING', clock_timestamp() + ?::bigint * interval '1 second',
                           clock_timestamp() + interval '${wait.inWholeSeconds} seconds', clock_timestamp())""",
                *owner.oauthArgs, ref.value, state, targetJson, context, caller.userId.value, pollSeconds,
            ) { it.executeUpdate() }
        }
        if (target is OAuthTarget.Mcp) {
            withContext(NonCancellable) { onMcpLiveChanged() }
        }
        return OAuthAttemptStarted(ref, challenge)
    }

    override suspend fun read(
        caller: UserContext, owner: ResourceOwner, ref: AttemptRef, expectedTarget: OAuthTarget?,
    ): OAuthAttemptState = database.suspendTransaction {
        requireResourceWrite(caller, owner)
        statement(
            """SELECT target_json, status, result_json, expires_at <= now()
               FROM cloud_oauth_attempts WHERE $ownAttempt AND attempt_id=? AND $interactive
               AND expires_at > now() - interval '$retention seconds'""", *owner.oauthArgs, caller.userId.value, ref.value,
        ) { stmt ->
            stmt.executeQuery().use { rows ->
                if (!rows.next()) rejectBusiness(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE)
                val status = rows.getString(2)
                val target = if (expectedTarget != null || status == "COMMITTED") {
                    Json.decodeFromString<OAuthTarget>(rows.getString(1))
                } else null
                if (expectedTarget != null) {
                    val create = (target as? OAuthTarget.OpenAi)?.target is OpenAiOAuthTarget.CreateNew
                    if (expectedTarget != target && !(create && expectedTarget == OAuthTarget.OpenAi())) {
                        rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "OAuth cursor does not match the original attempt.")
                    }
                }
                val expired = rows.getBoolean(4)
                val state = when (status) {
                    "PENDING" -> if (expired) OAuthAttemptState.Expired else OAuthAttemptState.WaitingForCallback
                    "EXCHANGING" -> if (expired) OAuthAttemptState.OutcomeUnknown else OAuthAttemptState.Processing
                    else -> Json.decodeFromString<OAuthAttemptState>(rows.getString(3))
                }
                state to target
            }
        }
    }.let { (state, target) ->
        if (state == OAuthAttemptState.Committed && target is OAuthTarget.OpenAi) oauth.syncCommittedOpenAiLogin()
        state
    }

    override suspend fun cancel(caller: UserContext, owner: ResourceOwner, ref: AttemptRef, pendingOnly: Boolean) {
        val from = if (pendingOnly) "'PENDING'" else "'PENDING','EXCHANGING'"
        val cancelledTarget = database.suspendTransaction {
            requireResourceWrite(caller, owner)
            finish(caller, owner, ref, from, "CANCELLED", OAuthAttemptState.Cancelled)
        }
        if (cancelledTarget != null) {
            changed(ref)
            if (cancelledTarget is OAuthTarget.Mcp) {
                withContext(NonCancellable) { onMcpLiveChanged() }
            }
        }
    }

    public suspend fun handleCallback(query: Map<String, List<String>>): Boolean {
        val state = query["state"]?.singleOrNull()?.takeIf(String::isNotBlank) ?: return false
        if (("code" in query) == ("error" in query)) return false
        val value = (query["code"] ?: query["error"])?.singleOrNull()?.takeIf(String::isNotBlank) ?: return false
        // A browser callback has no caller session. Resolve both principals only from the unique state.
        val (caller, owner) = database.suspendTransaction {
            statement(
                """SELECT a.owner_kind, a.tenant_id, a.user_id, u.user_id, u.tenant_role
                   FROM cloud_oauth_attempts a JOIN users u ON u.tenant_id=a.tenant_id
                     AND u.user_id=COALESCE(a.context_json::jsonb->>'initiator', a.user_id)
                   WHERE a.state=? AND $interactive AND a.status='PENDING' AND a.expires_at > clock_timestamp()
                     AND u.deleting_at IS NULL AND (a.owner_kind='user' OR u.tenant_role IN ('owner', 'admin'))""", state,
            ) { stmt ->
                stmt.executeQuery().use { rows ->
                    if (!rows.next()) return@suspendTransaction null
                    val role = tenantRole(rows.getString(5))
                    UserContext(UserId(rows.getString(4)), TenantId(rows.getString(2)), role) to
                        resourceOwner(rows.getString(1), rows.getString(2), rows.getString(3))
                }
            }
        } ?: return false
        return exchange(caller, owner, "state", state) { target, context ->
            if ("error" in query) return@exchange OAuthAttemptFailureReason.ProviderDenied
            val pending = Json.decodeFromString<McpOAuthPendingContext>(context)
            val name = (target as OAuthTarget.Mcp).serverName
            val access = database.suspendTransaction {
                requireResourceWrite(caller, owner)
                McpWrite(caller, owner, requireMcpServer(owner, name).serverId, name)
            }
            withContext(access) { mcpLogin.completeMcp(access.serverId, pending, value) }
            null
        }
    }

    private suspend fun exchange(
        caller: UserContext, owner: ResourceOwner,
        key: String, value: String, complete: suspend (OAuthTarget, String) -> OAuthAttemptFailureReason?,
    ): Boolean {
        val (ref, target, context) = database.suspendTransaction {
            requireResourceWrite(caller, owner)
            statement(
                """UPDATE cloud_oauth_attempts SET status='EXCHANGING', updated_at=clock_timestamp(), next_poll_at=NULL,
                   expires_at=clock_timestamp() + interval '${OAuthAttemptProcessing.inWholeSeconds} seconds'
                   WHERE $ownAttempt AND $key=? AND $interactive AND status='PENDING' AND expires_at > clock_timestamp()
                   RETURNING attempt_id, target_json, (context_json::jsonb - 'initiator')::text""",
                *owner.oauthArgs, caller.userId.value, value,
            ) { stmt ->
                stmt.executeQuery().use { rows ->
                    if (rows.next()) Triple(AttemptRef(rows.getString(1)), Json.decodeFromString<OAuthTarget>(rows.getString(2)), rows.getString(3))
                    else null
                }
            }
        } ?: return false
        withContext(NonCancellable) {
            // Notify on PENDING -> EXCHANGING so observers tighten their expiry deadline to 120s.
            if (target is OAuthTarget.Mcp) onMcpLiveChanged()
            val commit = OAuthCommit(caller, owner, target, ref)
            val handoffObserver = StorageHandoffObserver()
            val failure = try {
                withTimeoutOrNull(OAuthAttemptProcessing.inWholeMilliseconds) {
                    val reason = withContext(commit + handoffObserver) { complete(target, context) }
                    check(reason != null || commit.writeAttempted) { "OAuth credential transaction did not settle the attempt." }
                    reason
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (_: Exception) {
                if (handoffObserver.observed) throw StorageHandoff()
                if (commit.writeAttempted) OAuthAttemptFailureReason.PersistenceFailed else OAuthAttemptFailureReason.ExchangeFailed
            }
            if (handoffObserver.observed) throw StorageHandoff()
            if (failure != null) database.suspendTransaction {
                finish(caller, owner, ref, "'EXCHANGING'", "FAILED", OAuthAttemptState.Failed(failure))
            }
            changed(ref)
            if (target is OAuthTarget.Mcp) onMcpLiveChanged()
        }
        return true
    }

    private suspend fun deferPendingPollRound(
        caller: UserContext, owner: ResourceOwner,
        ref: AttemptRef,
        claim: DevicePollClaim,
        retryAfter: OpenAiDeviceCodePoll.TransientFailure.RetryAfter?,
    ) {
        val maxDelaySeconds = OAuthAttemptDeviceCodeWait.inWholeSeconds
        val minBackoffSeconds = (claim.challenge.intervalSeconds.coerceAtMost(maxDelaySeconds) * 2L)
            .coerceAtMost(maxDelaySeconds)
        var deferSeconds = minBackoffSeconds
        var untilParam: OffsetDateTime? = null
        when (retryAfter) {
            null -> Unit
            is OpenAiDeviceCodePoll.TransientFailure.RetryAfter.Delay -> {
                val delaySeconds = if (retryAfter.duration.isInfinite()) {
                    maxDelaySeconds
                } else {
                    val millis = retryAfter.duration.inWholeMilliseconds.coerceAtLeast(0L)
                    val ceilSeconds = if (millis == 0L) 0L else ((millis - 1L) / 1000L) + 1L
                    ceilSeconds.coerceAtMost(maxDelaySeconds)
                }
                deferSeconds = maxOf(minBackoffSeconds, delaySeconds)
            }
            is OpenAiDeviceCodePoll.TransientFailure.RetryAfter.Until -> {
                val epochSeconds = retryAfter.instant.epochSeconds
                when {
                    epochSeconds > MaxPgSafeEpochSeconds -> deferSeconds = maxDelaySeconds
                    epochSeconds < MinPgSafeEpochSeconds -> untilParam = null
                    else -> untilParam = OffsetDateTime.ofInstant(
                        java.time.Instant.ofEpochSecond(epochSeconds, retryAfter.instant.nanosecondsOfSecond.toLong()),
                        ZoneOffset.UTC,
                    )
                }
            }
        }
        database.suspendTransaction {
            (connection.connection as Connection).prepareStatement(
                """WITH ts AS (SELECT clock_timestamp() AS now_ts)
                   UPDATE cloud_oauth_attempts
                   SET updated_at = ts.now_ts,
                       next_poll_at = LEAST(
                           expires_at,
                           GREATEST(
                               ts.now_ts + (?::bigint * interval '1 second'),
                               COALESCE(?::timestamptz, '-infinity'::timestamptz)
                           )
                       )
                   FROM ts
                   WHERE $ownAttempt AND attempt_id = ?
                     AND $interactive
                     AND state IS NULL
                     AND status = 'PENDING'
                     AND expires_at > ts.now_ts
                     AND updated_at = ?
                     AND next_poll_at = ?""",
            ).use { stmt ->
                stmt.setLong(1, deferSeconds)
                if (untilParam != null) {
                    stmt.setObject(2, untilParam, Types.TIMESTAMP_WITH_TIMEZONE)
                } else {
                    stmt.setNull(2, Types.TIMESTAMP_WITH_TIMEZONE)
                }
                stmt.setString(3, owner.dbKind)
                stmt.setString(4, owner.dbTenantId)
                stmt.setString(5, owner.dbUserId)
                stmt.setString(6, caller.userId.value)
                stmt.setString(7, ref.value)
                stmt.setObject(8, claim.updatedAt, Types.TIMESTAMP_WITH_TIMEZONE)
                stmt.setObject(9, claim.nextPollAt, Types.TIMESTAMP_WITH_TIMEZONE)
                stmt.executeUpdate()
            }
        }
    }

    private suspend fun failPendingPollRound(
        caller: UserContext, owner: ResourceOwner,
        ref: AttemptRef,
        claim: DevicePollClaim,
        reason: OAuthAttemptFailureReason,
    ): Boolean = database.suspendTransaction {
        statement(
            """WITH locked AS (
                   SELECT attempt_id, expires_at FROM cloud_oauth_attempts
                   WHERE $ownAttempt AND attempt_id = ?
                     AND $interactive
                     AND state IS NULL
                     AND status = 'PENDING'
                     AND updated_at = ?
                     AND next_poll_at = ?
                   FOR UPDATE
               )
               UPDATE cloud_oauth_attempts AS a
               SET status = 'FAILED',
                   result_json = ?,
                   context_json = $clearedContext,
                   state = NULL,
                   next_poll_at = NULL,
                   updated_at = clock_timestamp(),
                   expires_at = clock_timestamp()
               FROM locked
               WHERE a.attempt_id = locked.attempt_id
                 AND locked.expires_at > clock_timestamp()""",
            *owner.oauthArgs, caller.userId.value, ref.value, claim.updatedAt, claim.nextPollAt,
            Json.encodeToString<OAuthAttemptState>(OAuthAttemptState.Failed(reason)),
        ) { stmt ->
            stmt.executeUpdate() == 1
        }
    }

    private suspend fun poll(caller: UserContext, owner: ResourceOwner, ref: AttemptRef) {
        val claim = database.suspendTransaction {
            requireResourceWrite(caller, owner)
            statement(
                """WITH ts AS (SELECT clock_timestamp() AS now_ts)
                   UPDATE cloud_oauth_attempts
                   SET updated_at = ts.now_ts,
                       next_poll_at = ts.now_ts + (context_json::jsonb->>'intervalSeconds')::bigint * interval '1 second'
                   FROM ts
                   WHERE $ownAttempt AND attempt_id = ?
                     AND $interactive
                     AND state IS NULL
                     AND status = 'PENDING'
                     AND expires_at > ts.now_ts
                     AND next_poll_at <= ts.now_ts
                   RETURNING (context_json::jsonb - 'initiator')::text, updated_at, next_poll_at""",
                *owner.oauthArgs, caller.userId.value, ref.value,
            ) { stmt ->
                stmt.executeQuery().use { rows ->
                    if (rows.next()) {
                        DevicePollClaim(
                            challenge = Json.decodeFromString<OpenAiDeviceCodeChallenge>(rows.getString(1)),
                            updatedAt = rows.getObject(2, OffsetDateTime::class.java),
                            nextPollAt = rows.getObject(3, OffsetDateTime::class.java),
                        )
                    } else {
                        null
                    }
                }
            }
        } ?: return
        when (val result = oauth.pollOpenAiDeviceCode(claim.challenge)) {
            is OpenAiResult.Failure ->
                if (failPendingPollRound(caller, owner, ref, claim, OAuthAttemptFailureReason.ProviderDenied)) changed(ref)
            is OpenAiResult.Success -> when (val poll = result.value) {
                OpenAiDeviceCodePoll.Pending -> Unit
                is OpenAiDeviceCodePoll.TransientFailure ->
                    deferPendingPollRound(caller, owner, ref, claim, poll.retryAfter)
                is OpenAiDeviceCodePoll.Authorized -> exchange(caller, owner, "attempt_id", ref.value) { target, _ ->
                    oauth.completeOpenAiDeviceCode(caller, owner, target as OAuthTarget.OpenAi, claim.challenge, poll.authorization)
                    null
                }
            }
        }
    }

    override fun observe(caller: UserContext, owner: ResourceOwner, ref: AttemptRef): Flow<OAuthAttemptState> = flow {
        coroutineScope {
            val wake = Channel<Unit>(Channel.CONFLATED)
            val subscription = launch {
                while (isActive && stopped.isActive) {
                    try {
                        redis.bus.withSubscription(oauthAttemptChannel(namespace, ref), capacity = 1, until = stopped) { messages ->
                            wake.trySend(Unit)
                            for (message in messages) wake.trySend(Unit)
                        }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        oauthAttemptLogger.warn { "OAuth subscription interrupted: ${failure.javaClass.simpleName}" }
                    }
                    if (stopped.isActive) delay(1000L)
                }
            }
            try {
                var previous: OAuthAttemptState? = null
                while (stopped.isActive) {
                    // Read after SUBSCRIBE, or on the device-code poll deadline if Redis is down.
                    withTimeoutOrNull(1000L) { wake.receive() }
                    if (!stopped.isActive) break
                    if (previous == OAuthAttemptState.WaitingForCallback) poll(caller, owner, ref)
                    val current = read(caller, owner, ref)
                    if (current != previous) emit(current)
                    if (current is OAuthAttemptState.Terminal) break
                    previous = current
                }
            } finally {
                subscription.cancel()
            }
        }
    }
}
