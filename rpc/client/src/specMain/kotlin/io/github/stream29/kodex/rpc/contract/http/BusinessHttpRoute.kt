package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.rpc.models.ActiveTextMaxEncodedFrameBytes
import kotlinx.serialization.KSerializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

public enum class BusinessHttpMethod { GET, POST }

public enum class BusinessHttpResponse(public val status: Int, public val event: BusinessSseEvent? = null) {
    Json(200), SqlJson(200), NoContent(204), Snapshot(200, BusinessSseEvent.Snapshot), Text(200, BusinessSseEvent.Text),
}

/** Admission is separate from transport credentials and the domain's object/lifecycle validation. */
public enum class BusinessPolicy {
    OperatorOnly, OperatorBearerSqlOnly, AgentCliAllowedReadOnly, AgentCliAllowedMcp, AgentCliAllowedEnvironmentConnect, AgentCliAllowedEnvironmentTerminal, AgentCliOwnAgentScoped, AgentCliAllowedAcpSession, AgentCliAllowedAcpSql,
    AcpCliOwnSessionScoped, CliOwnScheduleTargetScoped, AuthenticatedOperatorOrCli, CliAllowedEventAwait,
}

/** Identities *after* authentication (including same-origin/CSRF checks for Cookie requests). */
public enum class BusinessCaller { OperatorBearer, OperatorCookie, AgentCli, AcpCli, EnvironmentAgent, Unauthenticated }

public enum class BusinessAuthorization {
    Allowed, CheckBoundAgent, CheckBoundAcpSession, Unauthenticated, Forbidden, SqlRequiresOperatorBearer,
}

/**
 * Desktop authenticated relay forwards as OperatorBearer; never classify the upstream call by the
 * downstream loopback Cookie. A CheckBound result is not authorization to run a handler.
 */
public expect fun BusinessPolicy.authorizationFor(caller: BusinessCaller): BusinessAuthorization

/** Route-level admission for policy groups shared with the built-in Agent CLI. */
public expect fun BusinessHttpRoute<*, *, *>.authorizationFor(caller: BusinessCaller): BusinessAuthorization

/** Business object used by the existing owner, independent of the caller's ACL. */
public enum class BusinessScope {
    Global, Access, Directory, Settings, Account, OAuthTarget, OAuthAttempt, Environment, EnvironmentTerminal, SessionBinding,
    SessionGroup, SessionRoot, SpawnSource, PersistentAgent, ActiveAgent, AgentInvocation, HistoryWindow,
    CurrentTurn, ActiveOutput, Ask, McpServer, McpTool, ScheduleRecord, AcpConfig, AcpSession,
}

/** Target evidence required for a *live* bound CLI, never supplied by an Operator Cookie. */
public enum class BusinessAgentCliScope {
    None,
    /** Exact AgentId from the typed path, never another Agent in the same tree. */
    PathAgent,
    /** A01: verify source Agent and any nonblank invocation, then inject the binding. */
    SpawnSourceAndInvocation,
    /** A02: verify path Agent and any non-null invocation, then inject the binding. */
    PathAgentAndInvocation,
    /** Exact AcpSessionId from the typed path. */
    PathAcpSession,
    /** G50 and G74: check the trusted schedule target for either CLI identity. */
    StoredScheduleTarget,
}

public enum class BusinessRecovery {
    /** Same object/binding, one automatic retry on transient failure with jitter. */
    RetrySameQuery,
    ExplicitReadOnly,
    /** A read-only reconciliation can inform UI, but must not stand in for replay of a command. */
    NeverReplay,
    RefreshSnapshot,
    /** A clean EOF completes this stream. Reconnecting could replay already-delivered values. */
    FiniteStream,
    /** One final snapshot, with caller-managed retries so the body can be adjusted. */
    SingleSnapshot,
    /** On incomplete stream, GET the same ref before reconnecting; do not restart OAuth. */
    ReadOAuthAttempt,
    /** Use the same field and last applied UTF-8 byte offset or explicitly resynchronize. */
    ResumeText,
}

public enum class BusinessCancellation {
    ReadWaitOnly, DaemonRead, SqlRead, AcceptedWorkOwned, McpInvocation, SubscriptionOnly,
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
    QS(512 * 1024, 1024 * 1024, 5.seconds, BusinessCancellation.SqlRead, BusinessRecovery.ExplicitReadOnly),
    W(256 * 1024, 4 * 1024 * 1024, 30.seconds, BusinessCancellation.AcceptedWorkOwned, BusinessRecovery.NeverReplay),
    WX(16 * 1024 * 1024, 16 * 1024 * 1024, 30.seconds, BusinessCancellation.AcceptedWorkOwned, BusinessRecovery.NeverReplay),
    WL(256 * 1024, 4 * 1024 * 1024, 15.minutes, BusinessCancellation.AcceptedWorkOwned, BusinessRecovery.NeverReplay),
    WP(16 * 1024 * 1024, 16 * 1024 * 1024, 10.minutes, BusinessCancellation.AcceptedWorkOwned, BusinessRecovery.NeverReplay),
    WM(16 * 1024 * 1024, 16 * 1024 * 1024, 10.minutes, BusinessCancellation.McpInvocation, BusinessRecovery.NeverReplay),
    S(256 * 1024, 16 * 1024 * 1024, 15.seconds, BusinessCancellation.SubscriptionOnly, BusinessRecovery.RefreshSnapshot, 45.seconds),
    T(0, ActiveTextMaxEncodedFrameBytes, 15.seconds, BusinessCancellation.SubscriptionOnly, BusinessRecovery.ResumeText, 45.seconds),
}

public enum class BusinessFamily { Global, Agent, Acp }
public enum class BusinessToken { AgentId, AskId, AcpSessionId, Int, Long, UInt, ULong, Boolean, Opaque128 }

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
    /** Null for the three OAuth auxiliary operations. */
    public val legacyMethod: String?,
    public val policy: BusinessPolicy,
    public val scope: BusinessScope,
    public val agentCliScope: BusinessAgentCliScope,
    public val budget: BusinessBudget,
    public val wait: Duration = budget.wait,
    public val recovery: BusinessRecovery = budget.recovery,
    public val domainErrors: Set<BusinessErrorCode> = emptySet(),
) {
    /** Existing business compatibility marker, not a transport selector. */
    public val businessProtocol: String get() = BackendBusinessProtocol
    public val pathTemplate: String get() = BusinessHttpPrefix + relativePath
    public val requestBytes: Int get() = if (requestSerializer == null) 0 else budget.requestBytes
    public val positiveTestId: String get() = "$id+"
    public val negativeTestId: String get() = "$id−"
}

/** SQL G46 uses its existing result JSON, not the general business scalar rules. */
public expect fun <P, B, R> BusinessHttpRoute<P, B, R>.encodeValue(value: R): String
public expect fun <P, B, R> BusinessHttpRoute<P, B, R>.decodeValue(bytes: ByteArray): R
