package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlinx.serialization.KSerializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

public enum class BusinessHttpMethod { GET, POST }

/** G132–G138, G147–G149, A67–A68 and A73 require one exact match against the authenticated subject. Never log or trace its value. */
public const val SubjectHeader: String = "X-Kodex-Expected-Subject"
public expect val BusinessHttpRoute<*, *, *>.requiresExpectedSubject: Boolean

/**
 * Whether this route uses the single-result `POST + Snapshot + NeverReplay` write-wait transport
 * over the existing SSE frame envelope (small requests on [BusinessBudget.S], large requests on
 * [BusinessBudget.SX]). Keepalives and HTTP 200 never prove the write succeeded; the first
 * business value or error frame terminates the wait, and premature EOF is unconfirmed.
 */
public expect val BusinessHttpRoute<*, *, *>.isWriteWait: Boolean

/**
 * Whether the server must produce and frame the initial snapshot before committing HTTP 200.
 * True for [BusinessRecovery.RefreshSnapshot] streams plus `A53` and `G136`; false for
 * `FiniteStream` waits and `POST + Snapshot + NeverReplay` write-wait routes, which may emit
 * keepalives before the first business frame.
 */
public expect val BusinessHttpRoute<*, *, *>.awaitsFirstSnapshot: Boolean

/**
 * Whether this route requires a one-attempt pre-evaluation
 * [io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader], derived statically from the
 * route identity without inspecting the request body.
 *
 * Covers every [BusinessRecovery.NeverReplay] route (including `POST + Snapshot + NeverReplay`
 * write-wait routes) plus `A57` ([StatelessAgentRoutes.submit]), `A61`
 * ([StatelessAgentRoutes.switchLlm]), `A62` ([StatelessAgentRoutes.revertTo]), and `A74`
 * ([StatelessAgentRoutes.commitProgress]). Leaves `A59` (`resume`) and `A60` (`compact`) on
 * command-ID deduplication only.
 */
public expect val BusinessHttpRoute<*, *, *>.requiresCommandNonce: Boolean

/** Concatenate the three padded Base64URL UTF-8 strings, each prefixed by its decimal encoded length and ':'. */
public expect fun encodeExpectedSubject(backendInstanceId: String, userId: UserId, tenantId: TenantId): String

/** Maximum request body bytes for [body], or the route's raw read limit when [body] is null. */
public expect fun <B> BusinessHttpRoute<*, B, *>.requestBytesFor(body: B?): Int

/** Returns whether [bytes] satisfies the route's request limit and any G137 edit content budget for [body]. */
public expect fun <B> BusinessHttpRoute<*, B, *>.acceptsRequestBytes(body: B, bytes: UInt): Boolean

public enum class BusinessHttpResponse(public val status: Int, public val event: BusinessSseEvent? = null) {
    Json(200), NoContent(204), Snapshot(200, BusinessSseEvent.Snapshot),
}

/** Required resource binding. Global is explicitly outside the Agent domain. */
public enum class BusinessScope {
    Global, Access, Settings, Provider, OAuthTarget, OAuthAttempt, Environment, McpServer, AcpConfig,
    SessionRoot, SpawnSource, ForkSource, PersistentAgent, AgentConfiguration, AgentInvocation,
    HistoryWindow, CurrentTurn, LiveAgent, AgentState, ActiveOutput, Ask, ScheduleRecord, PersonalSchedules,
    PersonalCatalog, PersonalTabs, Subagents, PersonalTurnErrors, EnvironmentTerminal, TerminalList,
    AgentSql, EventObserve, AgentMedia,
}

public enum class BusinessRecovery {
    /** Same object/binding, one automatic retry on transient failure with jitter. */
    RetrySameQuery,
    /** A read-only reconciliation can inform UI, but must not stand in for replay of a command. */
    NeverReplay,
    /** The caller owns recovery using the original command ID. The transport must not retry. */
    TurnControl,
    RefreshSnapshot,
    /** A clean EOF completes this stream. Reconnecting could replay already-delivered values. */
    FiniteStream,
}

public enum class BusinessCancellation {
    ReadWaitOnly, DaemonRead, AcceptedWorkOwned, SubscriptionOnly,
}

/** Response bytes are uncompressed JSON bytes (unary) or encoded frame limit (stream). */
public enum class BusinessBudget(
    public val requestBytes: Int,
    public val responseBytes: Int,
    public val wait: Duration,
    public val cancellation: BusinessCancellation,
    public val recovery: BusinessRecovery,
    public val streamIdleTimeout: Duration? = null,
) {
    Q(256 * 1024, 4 * 1024 * 1024, 15.seconds, BusinessCancellation.ReadWaitOnly, BusinessRecovery.RetrySameQuery),
    QD(256 * 1024, 16 * 1024 * 1024, 30.seconds, BusinessCancellation.DaemonRead, BusinessRecovery.RetrySameQuery),
    QX(256 * 1024, 16 * 1024 * 1024, 30.seconds, BusinessCancellation.ReadWaitOnly, BusinessRecovery.RetrySameQuery),
    /** G129 must accept the full text ID of any invitation returned on the preceding page. */
    QI(16 * 1024 * 1024, 16 * 1024 * 1024, 30.seconds, BusinessCancellation.ReadWaitOnly, BusinessRecovery.RetrySameQuery),
    W(256 * 1024, 4 * 1024 * 1024, 30.seconds, BusinessCancellation.AcceptedWorkOwned, BusinessRecovery.NeverReplay),
    WX(16 * 1024 * 1024, 16 * 1024 * 1024, 30.seconds, BusinessCancellation.AcceptedWorkOwned, BusinessRecovery.NeverReplay),
    S(256 * 1024, 16 * 1024 * 1024, 15.seconds, BusinessCancellation.SubscriptionOnly, BusinessRecovery.RefreshSnapshot, 45.seconds),
    /** Large-request write-wait stream budget (16 MiB request/frame, 15s handshake, 45s idle). */
    SX(16 * 1024 * 1024, 16 * 1024 * 1024, 15.seconds, BusinessCancellation.AcceptedWorkOwned, BusinessRecovery.NeverReplay, 45.seconds),
}

public enum class BusinessFamily { Global, Agent, Auth }
public enum class BusinessToken { AgentId, AgentIdOrSelf, AskId, ProviderId, EnvironmentId, Int, Long, ULong, Opaque128, TerminalRef }

public data class BusinessUrlField(public val name: String, public val token: BusinessToken)

/**
 * Parameter layout and serializer for a typed path/query tuple. HTTP adapters must pass already
 * decoded path segments and query values separately, with duplicates intact.
 */
public class BusinessUrl<P> internal constructor(
    public val serializer: KSerializer<P>,
    public val path: List<BusinessUrlField> = emptyList(),
    public val query: List<BusinessUrlField> = emptyList(),
)

public data class BusinessUrlValues(public val path: Map<String, String>, public val query: Map<String, String>)

/** @throws kotlinx.serialization.SerializationException for missing, unknown, repeated or invalid fields. */
public expect fun <P> BusinessUrl<P>.decode(path: Map<String, List<String>>, query: Map<String, List<String>>): P

/** Emits decoded tokens; URI escaping is the transport adapter's responsibility. */
public expect fun <P> BusinessUrl<P>.encode(parameters: P): BusinessUrlValues

/** A fixed operation, not an invoke envelope; null body means reject any request body. */
public class BusinessHttpRoute<P, B, R> internal constructor(
    public val family: BusinessFamily,
    public val id: String,
    public val method: BusinessHttpMethod,
    public val relativePath: String,
    public val url: BusinessUrl<P>,
    public val requestSerializer: KSerializer<B>?,
    public val responseSerializer: KSerializer<R>,
    public val response: BusinessHttpResponse,
    public val businessMethod: String,
    public val scope: BusinessScope,
    public val budget: BusinessBudget,
    public val wait: Duration = budget.wait,
    public val recovery: BusinessRecovery = budget.recovery,
    public val domainErrors: Set<BusinessErrorCode> = emptySet(),
    public val successStatus: Int = response.status,
) {
    public val pathTemplate: String get() = BusinessHttpPrefix + relativePath
    public val requestBytes: Int get() = requestBytesFor(null)
    public val positiveTestId: String get() = "$id+"
    public val negativeTestId: String get() = "$id−"
}

public expect fun <P, B, R> BusinessHttpRoute<P, B, R>.encodeValue(value: R): String
public expect fun <P, B, R> BusinessHttpRoute<P, B, R>.decodeValue(bytes: ByteArray): R
