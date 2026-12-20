package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.mcp.contract.McpLogin
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.provider.OAuthAttemptStore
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
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.http.Url
import java.security.SecureRandom
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.Base64
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

public const val CloudMcpOAuthCallbackPath: String = "/oauth/mcp/callback"
private const val interactive = "attempt_id NOT LIKE 'refresh:%'"
private const val live = "$interactive AND status IN ('PENDING','EXCHANGING') AND expires_at > clock_timestamp()"
private val retention = OAuthAttemptTerminalRetention.inWholeSeconds
private val random = SecureRandom()
private val oauthAttemptLogger = KotlinLogging.logger {}

private inline fun <T> JdbcTransaction.statement(sql: String, vararg args: Any?, block: (PreparedStatement) -> T): T =
    (connection.connection as Connection).prepareStatement(sql).use { stmt ->
        args.forEachIndexed { i, value -> stmt.setObject(i + 1, value) }
        block(stmt)
    }

private fun JdbcTransaction.finish(
    ref: AttemptRef, from: String, status: String, result: OAuthAttemptState.Terminal,
): Boolean = statement(
    """WITH locked AS (
           SELECT attempt_id, expires_at FROM cloud_oauth_attempts
           WHERE attempt_id=? AND $interactive AND status IN ($from) FOR UPDATE
       )
       UPDATE cloud_oauth_attempts AS a SET status=?, result_json=?, context_json='{}', state=NULL,
       next_poll_at=NULL, updated_at=clock_timestamp(), expires_at=clock_timestamp()
       FROM locked WHERE a.attempt_id=locked.attempt_id AND locked.expires_at > clock_timestamp()""",
    ref.value, status, Json.encodeToString<OAuthAttemptState>(result),
) { it.executeUpdate() == 1 }

/** Invoked by the successful credential write, before that same transaction commits. */
internal class OAuthCommit(private val ref: AttemptRef, val mcp: Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OAuthCommit>

    var writeAttempted = false
        private set

    fun complete(tx: JdbcTransaction) {
        writeAttempted = true
        check(tx.finish(ref, "'EXCHANGING'", "COMMITTED", OAuthAttemptState.Committed)) {
            "Authorization is no longer current."
        }
    }
}

public class PostgresOAuthAttemptStore(
    private val database: PostgresDatabase,
    private val oauth: ProviderOAuth,
    private val mcpLogin: McpLogin,
    private val publicBaseUrl: String?,
    private val redis: SharedRedisClient,
    private val namespace: String,
    private val checkAdmission: () -> Unit,
) : OAuthAttemptStore, AutoCloseable {
    private val stopped = Job()
    private fun channel(ref: AttemptRef) = "kodex:oauth:$namespace:${ref.value}"

    init { oauth.attempts = this }

    override fun close() {
        if (oauth.attempts === this) oauth.attempts = null
        stopped.complete()
    }

    private suspend fun changed(ref: AttemptRef) {
        try {
            val delivered = withTimeoutOrNull(1500L) {
                redis.connectStrings().async().publish(channel(ref), "changed").awaitRedisCancellable()
            }
            if (delivered == null) oauthAttemptLogger.warn { "OAuth attempt wakeup timed out after commit." }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            oauthAttemptLogger.warn { "OAuth attempt wakeup failed after commit: ${failure.javaClass.simpleName}" }
        }
    }

    override suspend fun isBusy(target: OAuthTarget): Boolean = database.suspendTransaction {
        statement("SELECT 1 FROM cloud_oauth_attempts WHERE $live AND target_json=?", Json.encodeToString(target)) {
            it.executeQuery().use { rows -> rows.next() }
        }
    }

    override suspend fun cancelTarget(target: OAuthTarget) {
        val refs = database.suspendTransaction {
            statement("SELECT attempt_id FROM cloud_oauth_attempts WHERE $live AND target_json=?", Json.encodeToString(target)) {
                it.executeQuery().use { rows -> buildList { while (rows.next()) add(AttemptRef(rows.getString(1))) } }
            }
        }
        refs.forEach { cancel(it) }
    }

    override fun ensureAdmission(): Unit = checkAdmission()

    override suspend fun start(target: OAuthTarget): OAuthAttemptStarted {
        val ref = AttemptRef(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes)))
        val targetJson = Json.encodeToString(target)
        val challenge: OAuthChallenge
        val context: String
        val state: String?
        val pollSeconds: Long?
        when (target) {
            is OAuthTarget.OpenAi -> {
                val device = oauth.prepareOpenAiDeviceCode(target)
                challenge = OAuthChallenge.DeviceCode(device.verificationUrl, device.userCode)
                context = Json.encodeToString(device)
                state = null
                pollSeconds = device.intervalSeconds
            }
            is OAuthTarget.Mcp -> {
                val redirect = requireNotNull(publicBaseUrl).trimEnd('/') + CloudMcpOAuthCallbackPath
                val uri = Url(redirect)
                require(uri.protocol.name == "https" || uri.protocol.name == "http" && uri.host in setOf("localhost", "127.0.0.1"))
                require(uri.user == null && uri.password == null && uri.parameters.isEmpty() && uri.fragment.isEmpty())
                val login = mcpLogin.prepareMcp(target.serverName, redirect)
                val url = Url(login.authorizationUrl)
                require(login.authorizationUrl.encodeToByteArray().size <= 16_384)
                require(url.parameters.getAll("state") == listOf(login.state) && login.state.isNotBlank())
                require(url.parameters.getAll("redirect_uri") == listOf(redirect))
                require(url.protocol.name in setOf("https", "http") && url.user == null && url.password == null && url.fragment.isEmpty())
                challenge = OAuthChallenge.BrowserRedirect(login.authorizationUrl)
                context = Json.encodeToString(login.context)
                state = login.state
                pollSeconds = null
            }
        }
        val wait = if (state == null) OAuthAttemptDeviceCodeWait else OAuthAttemptPrepareAndWait
        database.suspendTransaction {
            // Serialize admission only, never network I/O or the user's wait.
            statement("SELECT pg_advisory_xact_lock(hashtext('cloud_oauth_attempts'), 0)") { it.execute() }
            statement("DELETE FROM cloud_oauth_attempts WHERE $interactive AND expires_at <= clock_timestamp() - interval '$retention seconds'") {
                it.executeUpdate()
            }
            statement("SELECT count(*), bool_or(target_json=?) FROM cloud_oauth_attempts WHERE $live", targetJson) {
                it.executeQuery().use { rows ->
                    rows.next()
                    if (rows.getInt(1) >= OAuthAttemptMaxActive || rows.getBoolean(2)) {
                        rejectBusiness(BusinessErrorCode.OAUTH_BUSY)
                    }
                }
            }
            statement(
                """INSERT INTO cloud_oauth_attempts
                   (attempt_id, state, target_json, context_json, status, next_poll_at, expires_at, updated_at)
                   VALUES (?, ?, ?, ?, 'PENDING', clock_timestamp() + ?::bigint * interval '1 second',
                           clock_timestamp() + interval '${wait.inWholeSeconds} seconds', clock_timestamp())""",
                ref.value, state, targetJson, context, pollSeconds,
            ) { it.executeUpdate() }
        }
        return OAuthAttemptStarted(ref, challenge)
    }

    override suspend fun read(ref: AttemptRef, expectedTarget: OAuthTarget?): OAuthAttemptState = database.suspendTransaction {
        statement(
            """SELECT target_json, status, result_json, expires_at <= now()
               FROM cloud_oauth_attempts WHERE attempt_id=? AND $interactive
               AND expires_at > now() - interval '$retention seconds'""", ref.value,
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

    override suspend fun cancel(ref: AttemptRef, pendingOnly: Boolean) {
        val from = if (pendingOnly) "'PENDING'" else "'PENDING','EXCHANGING'"
        if (database.suspendTransaction { finish(ref, from, "CANCELLED", OAuthAttemptState.Cancelled) }) changed(ref)
    }

    public suspend fun handleCallback(query: Map<String, List<String>>): Boolean {
        val state = query["state"]?.singleOrNull()?.takeIf(String::isNotBlank) ?: return false
        if (("code" in query) == ("error" in query)) return false
        val value = (query["code"] ?: query["error"])?.singleOrNull()?.takeIf(String::isNotBlank) ?: return false
        return exchange("state", state) { target, context ->
            if ("error" in query) return@exchange OAuthAttemptFailureReason.ProviderDenied
            val pending = Json.decodeFromString<McpOAuthPendingContext>(context)
            val initialized = mcpLogin.completeMcp((target as OAuthTarget.Mcp).serverName, pending, value)
            val commit = checkNotNull(currentCoroutineContext()[OAuthCommit])
            if (!commit.writeAttempted) database.suspendTransaction {
                val server = lockMcpServer(target.serverName)
                check(server != null && server.url == pending.serverUrl && server.oauth == initialized)
                commit.complete(this)
            }
            null
        }
    }

    private suspend fun exchange(
        key: String, value: String, complete: suspend (OAuthTarget, String) -> OAuthAttemptFailureReason?,
    ): Boolean {
        val (ref, target, context) = database.suspendTransaction {
            statement(
                """UPDATE cloud_oauth_attempts SET status='EXCHANGING', updated_at=clock_timestamp(), next_poll_at=NULL,
                   expires_at=clock_timestamp() + interval '${OAuthAttemptProcessing.inWholeSeconds} seconds'
                   WHERE $key=? AND $interactive AND status='PENDING' AND expires_at > clock_timestamp()
                   RETURNING attempt_id, target_json, context_json""", value,
            ) { stmt ->
                stmt.executeQuery().use { rows ->
                    if (rows.next()) Triple(AttemptRef(rows.getString(1)), Json.decodeFromString<OAuthTarget>(rows.getString(2)), rows.getString(3))
                    else null
                }
            }
        } ?: return false
        withContext(NonCancellable) {
            val commit = OAuthCommit(ref, target is OAuthTarget.Mcp)
            val failure = try {
                withTimeoutOrNull(OAuthAttemptProcessing.inWholeMilliseconds) {
                    withContext(commit) { complete(target, context) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (commit.writeAttempted) OAuthAttemptFailureReason.PersistenceFailed else OAuthAttemptFailureReason.ExchangeFailed
            }
            if (failure != null) fail(ref, "'EXCHANGING'", failure)
            changed(ref)
        }
        return true
    }

    private suspend fun fail(ref: AttemptRef, from: String, reason: OAuthAttemptFailureReason) =
        database.suspendTransaction { finish(ref, from, "FAILED", OAuthAttemptState.Failed(reason)) }

    private suspend fun poll(ref: AttemptRef) {
        val device = database.suspendTransaction {
            statement(
                """UPDATE cloud_oauth_attempts SET updated_at=now(),
                   next_poll_at=now() + (context_json::jsonb->>'intervalSeconds')::bigint * interval '1 second'
                   WHERE attempt_id=? AND $interactive AND state IS NULL AND status='PENDING'
                   AND expires_at > now() AND next_poll_at <= now() RETURNING context_json""", ref.value,
            ) { stmt ->
                stmt.executeQuery().use { rows ->
                    if (rows.next()) Json.decodeFromString<OpenAiDeviceCodeChallenge>(rows.getString(1)) else null
                }
            }
        } ?: return
        when (val result = oauth.pollOpenAiDeviceCode(device)) {
            is OpenAiResult.Failure -> if (fail(ref, "'PENDING'", OAuthAttemptFailureReason.ProviderDenied)) changed(ref)
            is OpenAiResult.Success -> when (val poll = result.value) {
                OpenAiDeviceCodePoll.Pending -> Unit
                is OpenAiDeviceCodePoll.Authorized -> exchange("attempt_id", ref.value) { target, _ ->
                    oauth.completeOpenAiDeviceCode(target as OAuthTarget.OpenAi, device, poll.authorization)
                    null
                }
            }
        }
    }

    override fun observe(ref: AttemptRef): Flow<OAuthAttemptState> = flow {
        coroutineScope {
            val wake = Channel<Unit>(Channel.CONFLATED)
            val subscription = launch {
                while (isActive && stopped.isActive) {
                    try {
                        redis.bus.withSubscription(channel(ref), capacity = 1, until = stopped) { messages ->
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
                    if (previous == OAuthAttemptState.WaitingForCallback) poll(ref)
                    val current = read(ref)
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
