@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitFrame
import io.github.stream29.kodex.app.cloudbackend.AwaitEventsCoordinator
import io.github.stream29.kodex.app.cloudbackend.AwaitEventsResume
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.CallerIdentity
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommandRegistry
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliContext
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOption
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.app.cloudbackend.cli.core.decodeStrictJson
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Transport-neutral frames for one bounded `event await` SSE segment. */
internal sealed interface CliEventAwaitFrame {
    data class Result(val value: AwaitEventsResult) : CliEventAwaitFrame
    data class Reconnect(val selectGroupId: String, val remainingMs: Long?) : CliEventAwaitFrame
}

/**
 * Decoupled server-side port for `POST /cli` `event await` and `--resume-group` continuations.
 *
 * Implementations bind each initial wait to one durable `select_group_id` and absolute deadline.
 * Resuming reads or continues that exact group and never registers a fresh group or resets its timeout.
 */
internal interface CliEventAwaitBackend {
    /** Validates targets, registers a durable select group, and returns its first bounded segment. */
    suspend fun openSegment(request: AwaitEventsRequest, callerOwner: String): Flow<CliEventAwaitFrame>

    /** Attaches to an existing durable select group by ID and returns its next bounded segment. */
    suspend fun resumeSegment(selectGroupId: String, callerOwner: String): Flow<CliEventAwaitFrame>
}

internal fun eventAwaitResumeArgs(selectGroupId: String): List<String> =
    listOf("event", "await", "--resume-group", selectGroupId)

private val EventAwaitHelpEpilog: String = """
    Each event has a type and the following fields:
      terminal_exited: terminal_id (opaque 128-bit base64url string)
      agent_stopped: agent_id, optional expected_cache_nonce (require an advanced cache epoch)
      ask_user_answered: agent_id, ask_id
      timeout: duration_ms (positive JSON integer)
    IDs other than terminal_id are JSON integers. Unknown fields are rejected.
    List each terminal_id, each agent_id for agent_stopped, and each (agent_id, ask_id) pair at most once.
    Specify at most one timeout.
    Omit timeout to wait without a deadline. The command prints one JSON result, including on timeout.

    Example:
      kodex event await --json '{"events":[{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},{"type":"timeout","duration_ms":300000}]}'
    To read the same JSON from a file:
      kodex event await --stdin < events.json
""".trimIndent()

/** Registers `kodex event await` (including server-issued `--resume-group` segment continuation). */
internal fun CliCommandRegistry.registerCliEventAwaitCommand(backend: CliEventAwaitBackend) {
    group("event", summary = "Wait for events across terminals, Agents, and user questions.")

    streaming(
        "event", "await",
        summary = "Wait until any listed event is satisfied or the optional timeout expires.",
        options = listOf(
            CliOption("--json", "JSON", "Inline JSON object with a nonempty events array."),
            CliOption("--stdin", description = "Read JSON object with a nonempty events array from standard input."),
            CliOption("--resume-group", "GROUP_ID", "Resume an existing durable event-await select group."),
        ),
        epilog = EventAwaitHelpEpilog,
    ) { args ->
        args.operands(0)
        val resumeGroup = args.option("--resume-group")
        val hasPayloadOption = args.option("--json") != null || args.flag("--stdin")
        val callerOwner = cliCallerOwnerKey()

        val segmentFrames = if (resumeGroup != null) {
            if (hasPayloadOption) cliUsage("--resume-group cannot be combined with --json or --stdin.")
            val trimmed = resumeGroup.trim()
            if (trimmed.isEmpty()) cliUsage("--resume-group must not be blank.")
            backend.resumeSegment(trimmed, callerOwner)
        } else {
            val rawPayload = args.textInput("--json", required = true)!!
            val request = decodeStrictJson(AwaitEventsRequest.serializer(), rawPayload, "Invalid event await JSON.")
            backend.openSegment(request, callerOwner)
        }

        CliResult.Stream(
            flow {
                try {
                    when (val frame = segmentFrames.firstOrNull()) {
                        is CliEventAwaitFrame.Result -> {
                            emit(
                                CliStreamFrame.Stdout(
                                    CliJson.encodeToString(AwaitEventsResult.serializer(), frame.value) + "\n",
                                ),
                            )
                            emit(CliStreamFrame.Exit(0))
                        }
                        is CliEventAwaitFrame.Reconnect -> {
                            emit(
                                CliStreamFrame.Reconnect(
                                    resumeArgs = eventAwaitResumeArgs(frame.selectGroupId),
                                    remainingMs = frame.remainingMs,
                                ),
                            )
                        }
                        null -> {
                            emit(CliStreamFrame.Stderr("${BusinessErrorCode.UNAVAILABLE.name}\n"))
                            emit(CliStreamFrame.Exit(1))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (rejected: BusinessRejected) {
                    emit(CliStreamFrame.Stderr("${rejected.code.name}\n"))
                    emit(CliStreamFrame.Exit(1))
                } catch (_: Exception) {
                    emit(CliStreamFrame.Stderr("${BusinessErrorCode.INTERNAL.name}\n"))
                    emit(CliStreamFrame.Exit(1))
                }
            },
        )
    }
}

private const val OperatorOwnerKey: String = "operator"

private fun CliContext.cliCallerOwnerKey(): String = when (val id = identity) {
    is CallerIdentity.OperatorBearer -> OperatorOwnerKey
    is CallerIdentity.AgentCli -> "agent:${id.host.agentId.value}:${id.host.invocationId}"
}

private data class CachedEventAwaitResume(
    val resume: AwaitEventsResume,
    val ownerKey: String,
    val retainUntil: Instant,
)

private val DefaultResumeCacheRetention: Duration = 5.minutes

/** Production adapter bridging [AwaitEventsCoordinator] to [CliEventAwaitBackend] for T20 wiring. */
internal fun AwaitEventsCoordinator.asCliEventAwaitBackend(
    clock: Clock = Clock.System,
    resumeCacheRetention: Duration = DefaultResumeCacheRetention,
): CliEventAwaitBackend = CoordinatorCliEventAwaitBackend(this, clock, resumeCacheRetention)

private class CoordinatorCliEventAwaitBackend(
    private val coordinator: AwaitEventsCoordinator,
    private val clock: Clock,
    private val resumeCacheRetention: Duration,
) : CliEventAwaitBackend {
    private val cachedResumes = ConcurrentHashMap<UUID, CachedEventAwaitResume>()

    override suspend fun openSegment(request: AwaitEventsRequest, callerOwner: String): Flow<CliEventAwaitFrame> {
        pruneExpired()
        val segment = coordinator.openSegment(request)
        val now = clock.now()
        val retainUntil = (segment.resume.deadline ?: now) + resumeCacheRetention
        cachedResumes[segment.resume.selectGroupId] = CachedEventAwaitResume(
            resume = segment.resume,
            ownerKey = callerOwner,
            retainUntil = retainUntil,
        )
        return segment.frames.toCliFrames()
    }

    override suspend fun resumeSegment(selectGroupId: String, callerOwner: String): Flow<CliEventAwaitFrame> {
        pruneExpired()
        val uuid = runCatching { UUID.fromString(selectGroupId) }.getOrElse {
            cliUsage("Invalid --resume-group '$selectGroupId': expected UUID.")
        }
        val cached = cachedResumes[uuid]
        val resume = if (cached != null) {
            if (cached.ownerKey != callerOwner && callerOwner != OperatorOwnerKey) {
                rejectBusiness(BusinessErrorCode.FORBIDDEN)
            }
            cached.resume
        } else {
            // Cross-node or post-restart resume: PostgreSQL still holds the durable select group,
            // its deadline, and any already-committed winner.
            AwaitEventsResume(selectGroupId = uuid, sources = emptyList(), deadline = null)
        }
        return coordinator.resumeSegment(resume).frames.toCliFrames()
    }

    private fun Flow<EventWaitFrame<AwaitEventsResult>>.toCliFrames(): Flow<CliEventAwaitFrame> = mapNotNull { frame ->
        when (frame) {
            EventWaitFrame.KeepAlive -> null
            is EventWaitFrame.Result -> CliEventAwaitFrame.Result(frame.value)
            is EventWaitFrame.Reconnect -> CliEventAwaitFrame.Reconnect(
                selectGroupId = frame.selectGroupId.toString(),
                remainingMs = frame.remainingMs,
            )
        }
    }

    private fun pruneExpired() {
        val now = clock.now()
        cachedResumes.entries.removeIf { it.value.retainUntil <= now }
    }
}
