package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.CliJson
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.contract.withFinalNewline
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellWireRequest
import io.github.stream29.kodex.rpc.models.EnvironmentOwnerClass
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.GenerateImageGifRequest
import io.github.stream29.kodex.rpc.models.GenerateImageRequest
import io.github.stream29.kodex.rpc.models.ListEnvironmentShellsRequest
import io.github.stream29.kodex.rpc.models.MaxImageReferenceImages
import io.github.stream29.kodex.rpc.models.RefreshEnvironmentShellsRequest
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.RunWebSearchRequest
import io.github.stream29.kodex.rpc.models.ScriptRunReadQuery
import io.github.stream29.kodex.rpc.models.SpawnScriptRunRequest
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellWireRequest
import io.github.stream29.kodex.rpc.models.WriteScriptRunRequest
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.utils.shellclient.ShellName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.DeserializationStrategy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val ScriptFollowInitialResumeDelay: Duration = 100.milliseconds
private val ScriptFollowMaxResumeDelay: Duration = 2.seconds
private val ScriptFollowResumeWindow: Duration = 12.seconds

/**
 * Registers the 14 Tools domain native CLI leaves (`script *`, `search`, `image`, `tool list`)
 * strictly over shared [io.github.stream29.kodex.rpc.contract.http.GlobalBusiness] ports.
 */
internal fun CliBusinessLeafRegistryBuilder.registerToolsLeaves() {
    // --- Shell / Custom Script Catalog (5 leaves) ---

    command(CliCommandId.ScriptList) { context, arguments ->
        context.operationPhase = "script_list"
        val environmentName = parseOptionalEnvSelector(arguments)
        val catalog = context.global.listEnvironmentShellsRequest(
            ListEnvironmentShellsRequest(
                environmentId = null,
                environmentName = environmentName,
                callerHint = if (environmentName == null) context.callerHintOrNull else null,
            ),
        )
        renderShellCatalog(catalog, routeId = GlobalBusinessRoutes.listEnvironmentShells.id)
    }

    command(CliCommandId.ScriptRefresh) { context, arguments ->
        context.operationPhase = "script_refresh"
        val environmentName = parseOptionalEnvSelector(arguments)
        val scope = arguments.writeScopeOrNull ?: ResourceScope.User
        val catalog = context.global.refreshEnvironmentShellsRequest(
            RefreshEnvironmentShellsRequest(
                environmentId = null,
                scope = scope,
                environmentName = environmentName,
                callerHint = if (environmentName == null) context.callerHintOrNull else null,
            ),
        )
        renderShellCatalog(catalog, routeId = GlobalBusinessRoutes.refreshEnvironmentShells.id)
    }

    command(CliCommandId.ScriptAdd) { context, arguments ->
        executeScriptCatalogUpsert(
            context = context,
            arguments = arguments,
            commandId = CliCommandId.ScriptAdd,
            mode = UpsertEnvironmentShellMode.CreateOnly,
            phase = "script_add",
        )
    }

    command(CliCommandId.ScriptUpdate) { context, arguments ->
        executeScriptCatalogUpsert(
            context = context,
            arguments = arguments,
            commandId = CliCommandId.ScriptUpdate,
            mode = UpsertEnvironmentShellMode.UpdateOnly,
            phase = "script_update",
        )
    }

    command(CliCommandId.ScriptRemove) { context, arguments ->
        context.operationPhase = "script_remove"
        val name = parseShellNameArg(arguments.positionals.single())
        val environmentName = parseOptionalEnvSelector(arguments)
        val scope = arguments.writeScopeOrNull ?: ResourceScope.User
        val catalog = context.global.deleteEnvironmentShellRequest(
            DeleteEnvironmentShellWireRequest(
                environmentId = null,
                name = name,
                scope = scope,
                environmentName = environmentName,
                callerHint = if (environmentName == null) context.callerHintOrNull else null,
            ),
        )
        renderShellCatalog(catalog, routeId = GlobalBusinessRoutes.deleteEnvironmentShell.id)
    }

    // --- Script Runs / Terminal (6 leaves) ---

    command(CliCommandId.ScriptSpawn) { context, arguments ->
        context.operationPhase = "script_spawn"
        val parsed = arguments.requireParsedStatic<ParsedStaticArgs.TerminalSpawn>()
        val environmentName = arguments.option("--env")?.also { raw ->
            if (raw.isBlank() || '\u0000' in raw) {
                throw CliBusinessUsageException("--env must not be blank or contain NUL bytes.")
            }
        }
        val cwd = (arguments.option("--cwd") ?: "~").also { raw ->
            if (raw.isBlank() || '\u0000' in raw) {
                throw CliBusinessUsageException("--cwd must not be blank or contain NUL bytes.")
            }
        }
        val interpreter = arguments.option("--interpreter")?.also { raw ->
            if (raw.isBlank() || '\u0000' in raw) {
                throw CliBusinessUsageException("--interpreter must not be blank or contain NUL bytes.")
            }
        }
        val resolved = context.resolveTextSlotForCommand(CliCommandId.ScriptSpawn, arguments)
        val commandText: String?
        val commandFile: RemoteFileRef?
        when (val slot = resolved.slot) {
            is CliResolvedTextSlot.InlineText -> {
                if (slot.text.isBlank()) {
                    throw CliBusinessUsageException("Script must not be blank.")
                }
                commandText = slot.text
                commandFile = null
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                commandText = null
                commandFile = buildRemoteFileRef(context, slot.rawPath)
            }
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify exactly one of SCRIPT, --file, --stdin.")
        }
        val result = context.global.spawnEnvironmentTerminal(
            SpawnScriptRunRequest(
                environmentName = environmentName,
                command = commandText,
                commandFile = commandFile,
                cwd = cwd,
                shell = interpreter,
                timeoutSeconds = parsed.timeoutSeconds,
                maxOutputTokens = parsed.maxOutputTokens,
                tty = !arguments.flag("--no-tty"),
                login = !arguments.flag("--no-login"),
                ttlSeconds = parsed.ttlSeconds,
                notifyOnExit = !arguments.flag("--no-notify"),
                callerHint = context.callerHintOrNull,
            ),
        )
        CliLocalOutput.scriptSpawn(result)
    }

    command(CliCommandId.ScriptRuns) { context, arguments ->
        context.operationPhase = "script_runs"
        val runs = context.global.listEnvironmentTerminalsFlow(
            environmentName = arguments.option("--env"),
            agentId = null,
        ).first()
        CliLocalOutput.scriptRuns(runs)
    }

    command(CliCommandId.ScriptDetails) { context, arguments ->
        context.operationPhase = "script_details"
        val ref = parseScriptRunRef(arguments.positionals.single())
        val details = context.global.getEnvironmentTerminalDetails(ref)
        CliLocalOutput.scriptDetails(details)
    }

    command(CliCommandId.ScriptRead) { context, arguments ->
        context.operationPhase = "script_read"
        val ref = parseScriptRunRef(arguments.positionals.single())
        val offset = arguments.parseScriptOffset()
        if (arguments.flag("--follow")) {
            followScriptOutput(context = context, ref = ref, startOffset = offset)
        } else {
            val limit = arguments.option("--limit")?.let { raw ->
                raw.toUIntOrNull() ?: throw CliBusinessUsageException("Invalid --limit value.")
            } ?: UInt.MAX_VALUE
            val slice = context.global.readEnvironmentTerminalOutput(
                ref = ref,
                query = ScriptRunReadQuery(offset = offset, limit = limit),
            )
            CliLocalOutput.scriptRead(slice)
        }
    }

    command(CliCommandId.ScriptWrite) { context, arguments ->
        context.operationPhase = "script_write"
        val ref = parseScriptRunRef(arguments.positionals[0])
        val closeInput = arguments.flag("--eof")
        val resolved = context.resolveTextSlotForCommand(CliCommandId.ScriptWrite, arguments)
        val chars: String?
        val charsFile: RemoteFileRef?
        when (val slot = resolved.slot) {
            is CliResolvedTextSlot.InlineText -> {
                chars = slot.text
                charsFile = null
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                chars = null
                charsFile = buildRemoteFileRef(context, slot.rawPath)
            }
            CliResolvedTextSlot.Absent -> {
                if (!closeInput) {
                    throw CliBusinessUsageException("Provide CHARS, --file, --stdin, or --eof.")
                }
                chars = null
                charsFile = null
            }
        }
        val result = context.global.writeEnvironmentTerminal(
            ref = ref,
            request = WriteScriptRunRequest(
                chars = chars,
                charsFile = charsFile,
                closeInput = closeInput,
                callerHint = context.callerHintOrNull,
            ),
        )
        CliLocalOutput.scriptWrite(result)
    }

    command(CliCommandId.ScriptKill) { context, arguments ->
        context.operationPhase = "script_kill"
        val ref = parseScriptRunRef(arguments.positionals.single())
        context.global.killEnvironmentTerminal(ref)
        CliLocalOutput.scriptKill(ref = ref, terminated = true)
    }

    // --- Search, Image & Tool Discovery (3 leaves) ---

    command(CliCommandId.Search) { context, arguments ->
        context.operationPhase = "search"
        val queries = arguments.values("--query")
        val domains = arguments.values("--domain")
        val recencyError = "Recency days must be non-negative."
        val recency = arguments.option("--recency")?.let { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0L } ?: throw CliBusinessUsageException(recencyError)
        }
        val explicitAgentId = arguments.explicitAgentId?.let(::AgentId)
        context.activeAgentId = explicitAgentId
        val resolved = context.resolveTextSlotForCommand(CliCommandId.Search, arguments)
        val request = when (val slot = resolved.slot) {
            is CliResolvedTextSlot.InlineText -> {
                val commands = decodeStrictCliJson(
                    serializer = SearchCommands.serializer(),
                    raw = slot.text,
                    errorMessage = "Invalid SearchCommands JSON.",
                )
                validateSearchRecency(commands, recencyError)
                RunWebSearchRequest(
                    commands = commands,
                    commandsFile = null,
                    agentId = explicitAgentId,
                    callerHint = context.callerHintOrNull,
                )
            }
            is CliResolvedTextSlot.RemoteFileRef -> RunWebSearchRequest(
                commands = null,
                commandsFile = buildRemoteFileRef(context, slot.rawPath),
                agentId = explicitAgentId,
                callerHint = context.callerHintOrNull,
            )
            CliResolvedTextSlot.Absent -> {
                if (queries.isEmpty()) {
                    throw CliBusinessUsageException("Specify exactly one of --query, --json, --file, --stdin.")
                }
                val commands = SearchCommands(
                    searchQuery = queries.map { q ->
                        SearchQuery(q = q, recency = recency, domains = domains.ifEmpty { null })
                    },
                )
                RunWebSearchRequest(
                    commands = commands,
                    commandsFile = null,
                    agentId = explicitAgentId,
                    callerHint = context.callerHintOrNull,
                )
            }
        }
        val response = context.global.runWebSearch(request)
        CliLocalOutput.search(response)
    }

    command(CliCommandId.Image) { context, arguments ->
        context.operationPhase = "image"
        val parsed = arguments.requireParsedStatic<ParsedStaticArgs.Image>()
        val prompt = parsed.prompt.trim().takeIf(String::isNotEmpty)
            ?: throw CliBusinessUsageException("--prompt must not be blank.")
        val environmentName = arguments.option("--env")?.also { raw ->
            if (raw.isBlank() || '\u0000' in raw) {
                throw CliBusinessUsageException("--env must not be blank or contain NUL bytes.")
            }
        }
        val referenceImagePaths = arguments.values("--image").also { paths ->
            if (paths.size > MaxImageReferenceImages) {
                throw CliBusinessUsageException(
                    "At most $MaxImageReferenceImages reference images are supported (got ${paths.size}).",
                )
            }
            paths.forEachIndexed { index, raw ->
                if (raw.isBlank() || '\u0000' in raw) {
                    throw CliBusinessUsageException(
                        "Reference image #${index + 1} path must not be blank or contain NUL bytes.",
                    )
                }
            }
        }
        val gif = if (arguments.flag("--gif")) {
            GenerateImageGifRequest(
                frameCount = parsed.frameCount,
                frameDurationMs = parsed.frameDurationMs,
            )
        } else {
            null
        }
        val explicitAgentId = arguments.explicitAgentId?.let(::AgentId)
        context.activeAgentId = explicitAgentId
        val result = context.global.generateImage(
            GenerateImageRequest(
                prompt = prompt,
                referenceImagePaths = referenceImagePaths,
                environmentName = environmentName,
                agentId = explicitAgentId,
                gif = gif,
                callerHint = context.callerHintOrNull,
            ),
        )
        CliLocalOutput.image(result)
    }

    command(CliCommandId.ToolList) { context, _ ->
        context.operationPhase = "tool_list"
        val servers = context.global.getMcpServersFlow().first()
        CliLocalOutput.toolList(servers.toDynamicMcpCommands())
    }
}

private suspend fun executeScriptCatalogUpsert(
    context: CliBusinessLeafContext,
    arguments: CliArguments,
    commandId: CliCommandId,
    mode: UpsertEnvironmentShellMode,
    phase: String,
): CliBusinessOutput {
    context.operationPhase = phase
    val name = parseShellNameArg(arguments.positionals.single())
    val base = if (mode == UpsertEnvironmentShellMode.CreateOnly) {
        parseShellNameArg(checkNotNull(arguments.option("--base")) { "Missing validated --base." })
    } else {
        arguments.option("--base")?.let(::parseShellNameArg)
    }
    val environmentName = parseOptionalEnvSelector(arguments)
    val description = arguments.option("--description")
    val scope = arguments.writeScopeOrNull ?: ResourceScope.User

    val resolved = context.resolveTextSlotForCommand(commandId, arguments)
    val script: String?
    val scriptFile: RemoteFileRef?
    when (val slot = resolved.slot) {
        is CliResolvedTextSlot.InlineText -> {
            if (slot.text.isBlank() || '\u0000' in slot.text) {
                throw CliBusinessUsageException("Custom script must not be blank or contain NUL bytes.")
            }
            script = slot.text
            scriptFile = null
        }
        is CliResolvedTextSlot.RemoteFileRef -> {
            script = null
            scriptFile = buildRemoteFileRef(context, slot.rawPath)
        }
        CliResolvedTextSlot.Absent -> {
            if (mode == UpsertEnvironmentShellMode.CreateOnly) {
                throw CliBusinessUsageException("Specify --script, --file, or --stdin.")
            }
            script = null
            scriptFile = null
        }
    }

    val callerHint = if (environmentName == null || scriptFile != null) {
        context.callerHintOrNull
    } else {
        null
    }
    val catalog = context.global.upsertEnvironmentShellRequest(
        UpsertEnvironmentShellWireRequest(
            environmentId = null,
            name = name,
            base = base,
            script = script,
            description = description,
            mode = mode,
            scope = scope,
            environmentName = environmentName,
            scriptFile = scriptFile,
            callerHint = callerHint,
        ),
    )
    return renderShellCatalog(catalog, routeId = GlobalBusinessRoutes.upsertEnvironmentShell.id)
}

private suspend fun followScriptOutput(
    context: CliBusinessLeafContext,
    ref: ScriptRunRef,
    startOffset: ULong,
): CliBusinessOutput {
    val timeSource = TimeSource.Monotonic
    var checkpoint = startOffset
    var streamStarted = false
    var retryUntil: TimeMark? = null
    var backoff = ScriptFollowInitialResumeDelay

    while (true) {
        currentCoroutineContext().ensureActive()
        val attemptStartOffset = checkpoint
        var pending: ByteArray? = null
        var attemptCheckpoint = attemptStartOffset
        var attached: TimeMark? = null
        var finished = false
        var writeFailed = false

        val attemptFailure: BusinessCallException? = try {
            context.global.followEnvironmentTerminalOutput(ref = ref, offset = attemptStartOffset)
                .takeWhile { frame ->
                    if (!streamStarted) {
                        streamStarted = true
                        context.markWriteOrStreamStarted()
                    }
                    if (attached == null) {
                        attached = timeSource.markNow()
                    }
                    val slice = pending?.let { prefix ->
                        val prefixLen = prefix.size.toULong()
                        if (frame.slice.offset < prefixLen) {
                            throw IllegalStateException(
                                "Script follow frame offset ${frame.slice.offset} moved behind pending UTF-8 prefix ($prefixLen bytes).",
                            )
                        }
                        frame.slice.copy(
                            head = prefix + frame.slice.head,
                            offset = frame.slice.offset - prefixLen,
                        )
                    } ?: frame.slice
                    val running = frame.lifecycle == TerminalLifecycle.Running
                    val rendered = CliLocalOutput.renderScriptFollowSlice(slice, running)
                    if (rendered.nextOffset < attemptCheckpoint) {
                        throw IllegalStateException(
                            "Script follow offset moved backwards from $attemptCheckpoint to ${rendered.nextOffset}.",
                        )
                    }
                    pending = rendered.pending
                    val done = !running && rendered.nextOffset >= slice.totalByteCount
                    if (rendered.text.isNotEmpty() || done) {
                        val line = CliLocalOutput.formatScriptFollowLine(frame, rendered)
                        if (!context.writeStdout(line)) {
                            writeFailed = true
                            return@takeWhile false
                        }
                        checkpoint = rendered.nextOffset
                        attemptCheckpoint = rendered.nextOffset
                        if (done) {
                            finished = true
                            return@takeWhile false
                        }
                    } else if (rendered.nextOffset > attemptCheckpoint) {
                        checkpoint = rendered.nextOffset
                        attemptCheckpoint = rendered.nextOffset
                    }
                    true
                }
                .collect {}
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BusinessCallException) {
            failure
        }

        if (writeFailed) return CliBusinessOutput.Streamed(exitCode = 1)
        if (finished) return CliBusinessOutput.Streamed(exitCode = 0)

        if (attemptFailure != null) {
            if (!streamStarted || !attemptFailure.isFollowTransientDisconnect()) {
                throw attemptFailure
            }
        } else if (!streamStarted) {
            return CliLocalOutput.raw(
                body = "${BusinessErrorCode.UNAVAILABLE.name}\n",
                exitCode = 1,
                statusCode = BusinessErrorCode.UNAVAILABLE.status,
            )
        }

        val progressed = checkpoint > attemptStartOffset ||
            attached?.elapsedNow()?.let { it >= ScriptFollowResumeWindow } == true
        val deadline = if (retryUntil == null || progressed) {
            backoff = ScriptFollowInitialResumeDelay
            timeSource.markNow() + ScriptFollowResumeWindow
        } else {
            retryUntil
        }
        if (-deadline.elapsedNow() <= backoff) {
            val diagnostic = attemptFailure?.cliDiagnostic(context.config.token)?.takeIf(String::isNotBlank)
                ?: "Script follow stream ended before completion; the outcome is unknown."
            return CliLocalOutput.raw(
                body = diagnostic.withFinalNewline(),
                exitCode = 1,
                statusCode = BusinessErrorCode.UNAVAILABLE.status,
            )
        }
        retryUntil = deadline
        delay(backoff)
        backoff = minOf(backoff * 2, ScriptFollowMaxResumeDelay)
    }
}

private fun renderShellCatalog(
    catalog: EnvironmentShellCatalog,
    routeId: String,
): CliBusinessOutput.Rendered {
    val ownerClass = catalog.ownerClass ?: throw BusinessCallException(
        failure = BusinessCallFailure.Unconfirmed,
        routeId = routeId,
        detail = "Environment shell catalog response omitted initial environment owner class.",
    )
    return CliLocalOutput.scriptCatalog(
        catalog = catalog.copy(ownerClass = null),
        owner = ownerClass.cliWireOwner(),
    )
}

private fun EnvironmentOwnerClass.cliWireOwner(): String = when (this) {
    EnvironmentOwnerClass.User -> "user"
    EnvironmentOwnerClass.Tenant -> "tenant"
    EnvironmentOwnerClass.Platform -> "platform"
}

private fun parseOptionalEnvSelector(arguments: CliArguments): String? =
    arguments.option("--env")?.also { raw ->
        if (raw.isBlank() || '\u0000' in raw) {
            throw CliBusinessUsageException("--env must not be blank or contain NUL bytes.")
        }
    }

private fun parseShellNameArg(raw: String): String {
    val trimmed = raw.trim()
    return try {
        ShellName(trimmed).value
    } catch (_: IllegalArgumentException) {
        throw CliBusinessUsageException(
            "Invalid script name '$raw': must match [A-Za-z0-9][A-Za-z0-9._-]{0,63}.",
        )
    }
}

private fun parseScriptRunRef(raw: String): ScriptRunRef =
    try {
        ScriptRunRef(raw)
    } catch (_: IllegalArgumentException) {
        throw CliBusinessUsageException(
            "Invalid run-id '$raw': expected AGENT:LOCAL, cli:LOCAL, or an existing opaque reference.",
        )
    }

private fun CliArguments.parseScriptOffset(): ULong = option("--offset")?.let { raw ->
    raw.toULongOrNull() ?: throw CliBusinessUsageException("Invalid --offset value.")
} ?: 0uL

private fun buildRemoteFileRef(context: CliBusinessLeafContext, rawPath: String): RemoteFileRef {
    if (rawPath.isBlank() || '\u0000' in rawPath) {
        throw CliBusinessUsageException("--file must not be blank or contain NUL bytes.")
    }
    val safeWorkingDir = context.workingDirectory?.takeIf { it.isNotBlank() && '\u0000' !in it }
    return if (safeWorkingDir == context.workingDirectory?.takeIf(String::isNotBlank)) {
        context.remoteFileRef(rawPath)
    } else {
        RemoteFileRef(path = rawPath, environment = null, callerCwd = safeWorkingDir)
    }
}

private fun <T> decodeStrictCliJson(
    serializer: DeserializationStrategy<T>,
    raw: String,
    errorMessage: String,
): T = try {
    CliJson.decodeFromString(serializer, raw)
} catch (_: IllegalArgumentException) {
    throw CliBusinessUsageException(errorMessage)
}

private fun validateSearchRecency(commands: SearchCommands, errorMessage: String) {
    commands.searchQuery?.forEach { query ->
        val days = query.recency
        if (days != null && days < 0L) {
            throw CliBusinessUsageException(errorMessage)
        }
    }
}

private fun BusinessCallException.isFollowTransientDisconnect(): Boolean = when (val f = failure) {
    BusinessCallFailure.Transient -> true
    is BusinessCallFailure.Reported -> f.error.code == BusinessErrorCode.UNAVAILABLE
    BusinessCallFailure.NotSent,
    BusinessCallFailure.Unconfirmed,
    -> false
}

private inline fun <reified T : ParsedStaticArgs> CliArguments.requireParsedStatic(): T =
    parsed as? T
        ?: error("Unexpected parsed arguments ${parsed::class.simpleName} for ${T::class.simpleName}.")
