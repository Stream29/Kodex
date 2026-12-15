@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.env.protocol.EnvironmentId
import kotlin.test.assertContentEquals
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliOAuthResumeTarget
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliMediaGateway
import io.github.stream29.kodex.app.cloudbackend.cli.core.RecordingCliMediaFiles
import io.github.stream29.kodex.app.cloudbackend.cli.core.operatorContext
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.CorePrivateSequences
import io.github.stream29.kodex.agentstorage.postgres.CorePrivateTables
import io.github.stream29.kodex.app.cloudbackend.BusinessCredential
import io.github.stream29.kodex.app.cloudbackend.BusinessCredentialKey
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.CallerIdentity
import io.github.stream29.kodex.app.cloudbackend.CloudAuthTables
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliContext
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.FakeCliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.agentContext
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.models.AgentSqlColumn
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlInputBytes
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlRelation
import io.github.stream29.kodex.rpc.models.AgentSqlResultBytes
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import io.github.stream29.kodex.rpc.models.AgentSqlResultRows
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ImageGifOptions
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

val cliOAuthImageSqlTest by testSuite(compartment = { TestCompartment.RealTime }) {
    // =========================================================================
    // 1. OAuth Streaming: provider login, mcp add --oauth, mcp login
    // =========================================================================

    test("AgentCli provider login streams the device code and completes without releasing the committed attempt") {
        val oauth = FakeCliOAuthBackend()
        val ref = testAttemptRef(1)
        val stateFlow = MutableStateFlow<OAuthAttemptState>(OAuthAttemptState.WaitingForCallback)
        oauth.nextStarted = OAuthAttemptStarted(
            ref = ref,
            challenge = OAuthChallenge.DeviceCode(
                verificationUrl = "https://auth.openai.com/codex/device",
                userCode = "ABCD-1234",
            ),
        )
        oauth.statesByRef[ref] = stateFlow

        val engine = buildStreamingEngine(oauth = oauth)
        val result = assertIs<CliResult.Stream>(
            engine.execute(agentContext(FakeCliCoreBackend.SampleHost, listOf("provider", "login", "--label", "work-chatgpt"))),
        )

        val frames = mutableListOf<CliStreamFrame>()
        coroutineScope {
            val collector = launch {
                result.frames.collect { frame ->
                    frames += checkNotNull(frame)
                    if (frame is CliStreamFrame.Stderr) {
                        stateFlow.value = OAuthAttemptState.Processing
                        stateFlow.value = OAuthAttemptState.Committed
                    }
                }
            }
            collector.join()
        }

        assertEquals<List<OAuthTarget>>(
            listOf(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("work-chatgpt"))),
            oauth.startedTargets,
        )
        assertTrue(oauth.releasedRefs.isEmpty(), "Committed attempt must not call releasePendingOAuthAttempt")
        assertEquals(3, frames.size)

        val stderr = assertIs<CliStreamFrame.Stderr>(frames[0])
        assertContains(stderr.text, "https://auth.openai.com/codex/device")
        assertContains(stderr.text, "ABCD-1234")

        val stdout = assertIs<CliStreamFrame.Stdout>(frames[1])
        val json = Json.parseToJsonElement(stdout.text).jsonObject
        assertEquals("committed", json["status"]?.jsonPrimitive?.content)

        assertEquals(CliStreamFrame.Exit(0), frames[2])
    }

    test("provider login rejects conflicting --label and --relogin for both CLI credentials") {
        val oauth = FakeCliOAuthBackend()
        val engine = buildStreamingEngine(oauth = oauth)
        val args = listOf("provider", "login", "--label", "a", "--relogin", "p1")
        for (context in listOf(operatorCtx(args), agentContext(FakeCliCoreBackend.SampleHost, args))) {
            val conflict = assertIs<CliResult.Text>(engine.execute(context))
            assertEquals(2, conflict.exitCode)
            assertContains(conflict.body, "--label, --relogin are mutually exclusive.")
        }
        assertTrue(oauth.startedTargets.isEmpty())
    }

    test("provider login immediately calls releasePendingOAuthAttempt when client disconnects early") {
        val oauth = FakeCliOAuthBackend()
        val ref = testAttemptRef(2)
        val stateFlow = MutableStateFlow<OAuthAttemptState>(OAuthAttemptState.WaitingForCallback)
        oauth.nextStarted = OAuthAttemptStarted(
            ref = ref,
            challenge = OAuthChallenge.DeviceCode(
                verificationUrl = "https://auth.openai.com/codex/device",
                userCode = "DISC-9999",
            ),
        )
        oauth.statesByRef[ref] = stateFlow

        val engine = buildStreamingEngine(oauth = oauth)
        val result = assertIs<CliResult.Stream>(engine.execute(operatorCtx(listOf("provider", "login"))))

        val challengeReceived = CompletableDeferred<CliStreamFrame.Stderr>()
        coroutineScope {
            val clientJob = launch {
                result.frames.collect { frame ->
                    if (frame is CliStreamFrame.Stderr) {
                        challengeReceived.complete(frame)
                    }
                }
            }
            val stderr = challengeReceived.await()
            assertContains(stderr.text, "DISC-9999")
            assertTrue(oauth.releasedRefs.isEmpty())

            // Simulate early client disconnect (SSE stream cancelled by Ktor HttpRequestLifecycle)
            clientJob.cancelAndJoin()
        }

        assertEquals(listOf(ref), oauth.releasedRefs, "Early client disconnect must immediately release pending attempt")
    }

    test("AgentCli can add an OAuth MCP server and log in again, alongside non-OAuth mcp add") {
        val core = FakeCliCoreBackend()
        val oauth = FakeCliOAuthBackend(
            publicBackendUrl = "https://cloud.example.test/kodex",
            initialSettings = core.settings,
        )
        val ref = testAttemptRef(3)
        val stateFlow = MutableStateFlow<OAuthAttemptState>(OAuthAttemptState.WaitingForCallback)
        oauth.nextStarted = OAuthAttemptStarted(
            ref = ref,
            challenge = OAuthChallenge.BrowserRedirect("https://idp.example.test/authorize?state=xyz"),
        )
        oauth.statesByRef[ref] = stateFlow

        val engine = createCliCoreEngine(core) {
            registerCliOAuthCommands(oauth, segmentDuration = null)
        }

        // 1. Non-OAuth `mcp add` still routes cleanly to T17a handler
        val plainResult = assertIs<CliResult.Text>(
            engine.execute(operatorCtx(listOf("mcp", "add", "plain-mcp", "--url", "https://plain.example.test/mcp"))),
        )
        assertEquals(0, plainResult.exitCode)
        assertTrue(oauth.startedTargets.isEmpty())

        // 2. OAuth `mcp add --oauth` routes to T17b streaming variant
        val streamResult = assertIs<CliResult.Stream>(
            engine.execute(
                agentContext(
                    FakeCliCoreBackend.SampleHost,
                    listOf(
                        "mcp", "add", "secure-mcp",
                        "--url", "https://secure.example.test/mcp",
                        "--oauth",
                        "--scope", "read,write",
                        "--header", "X-Custom=ok",
                    ),
                ),
            ),
        )

        val frames = mutableListOf<CliStreamFrame>()
        coroutineScope {
            launch {
                streamResult.frames.collect { frame ->
                    frames += checkNotNull(frame)
                    if (frame is CliStreamFrame.Stderr) {
                        stateFlow.value = OAuthAttemptState.Committed
                    }
                }
            }.join()
        }

        val saved = assertIs<McpServerConfiguration.StreamableHttp>(oauth.settings.mcpServers["secure-mcp"])
        val savedOAuth = assertNotNull(saved.oauth)
        assertEquals("https://cloud.example.test/kodex/oauth/mcp/callback", savedOAuth.client.redirectUri)
        assertEquals(listOf("read", "write"), savedOAuth.scopes)
        assertEquals<List<OAuthTarget>>(listOf(OAuthTarget.Mcp("secure-mcp")), oauth.startedTargets)
        assertTrue(oauth.releasedRefs.isEmpty())

        val stderr = assertIs<CliStreamFrame.Stderr>(frames[0])
        assertContains(stderr.text, "https://idp.example.test/authorize?state=xyz")
        val stdout = assertIs<CliStreamFrame.Stdout>(frames[1])
        val json = Json.parseToJsonElement(stdout.text).jsonObject
        assertEquals("secure-mcp", json["name"]?.jsonPrimitive?.content)
        assertEquals("streamable_http", json["transport"]?.jsonPrimitive?.content)
        assertEquals(true, json["oauth_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(CliStreamFrame.Exit(0), frames[2])

        val loginRef = testAttemptRef(9)
        val loginUrl = "https://idp.example.test/authorize?state=relogin"
        oauth.nextStarted = OAuthAttemptStarted(loginRef, OAuthChallenge.BrowserRedirect(loginUrl))
        oauth.statesByRef[loginRef] = MutableStateFlow(OAuthAttemptState.Committed)
        val login = assertIs<CliResult.Stream>(
            engine.execute(agentContext(FakeCliCoreBackend.SampleHost, listOf("mcp", "login", "secure-mcp"))),
        ).frames.toList()
        assertEquals(3, login.size)
        assertContains(assertIs<CliStreamFrame.Stderr>(login.first()).text, loginUrl)
        val loginJson = Json.parseToJsonElement(assertIs<CliStreamFrame.Stdout>(login[1]).text).jsonObject
        assertEquals("secure-mcp", loginJson["name"]?.jsonPrimitive?.content)
        assertEquals("committed", loginJson["status"]?.jsonPrimitive?.content)
        assertEquals(CliStreamFrame.Exit(0), login.last())
        assertEquals<List<OAuthTarget>>(List(2) { OAuthTarget.Mcp("secure-mcp") }, oauth.startedTargets)
        assertTrue(oauth.releasedRefs.isEmpty())
    }

    test("mcp add --oauth immediately calls releasePendingOAuthAttempt on early disconnect and supports zero-duplicate segment reconnect") {
        // Part A: early disconnect releases pending attempt immediately
        val oauthDisconnect = FakeCliOAuthBackend()
        val discRef = testAttemptRef(4)
        oauthDisconnect.nextStarted = OAuthAttemptStarted(
            ref = discRef,
            challenge = OAuthChallenge.BrowserRedirect("https://idp.example.test/authorize?state=disc"),
        )
        oauthDisconnect.statesByRef[discRef] = MutableStateFlow(OAuthAttemptState.WaitingForCallback)
        val disconnectEngine = buildStreamingEngine(oauth = oauthDisconnect)

        val discStream = assertIs<CliResult.Stream>(
            disconnectEngine.execute(
                operatorCtx(listOf("mcp", "add", "disc-mcp", "--url", "https://disc.example.test/mcp", "--oauth")),
            ),
        )
        val sawLink = CompletableDeferred<Unit>()
        coroutineScope {
            val job = launch {
                discStream.frames.collect { frame ->
                    if (frame is CliStreamFrame.Stderr) sawLink.complete(Unit)
                }
            }
            sawLink.await()
            job.cancelAndJoin()
        }
        assertEquals(listOf(discRef), oauthDisconnect.releasedRefs)

        // Part B: segment timeout emits Reconnect without releasing, and resume does not recreate settings or restart OAuth
        val oauthReconnect = FakeCliOAuthBackend()
        val recRef = testAttemptRef(5)
        val recState = MutableStateFlow<OAuthAttemptState>(OAuthAttemptState.WaitingForCallback)
        oauthReconnect.nextStarted = OAuthAttemptStarted(
            ref = recRef,
            challenge = OAuthChallenge.BrowserRedirect("https://idp.example.test/authorize?state=rec"),
        )
        oauthReconnect.statesByRef[recRef] = recState

        val reconnectEngine = buildStreamingEngine(oauth = oauthReconnect, oauthSegmentDuration = 40.milliseconds)

        val seg1 = assertIs<CliResult.Stream>(
            reconnectEngine.execute(
                operatorCtx(listOf("mcp", "add", "rec-mcp", "--url", "https://rec.example.test/mcp", "--oauth")),
            ),
        )
        val seg1Frames = seg1.frames.toList()
        assertEquals(2, seg1Frames.size)
        assertIs<CliStreamFrame.Stderr>(seg1Frames[0])
        val reconnect = assertIs<CliStreamFrame.Reconnect>(seg1Frames[1])
        assertEquals(CliResumeCursor.OAuthAttempt(recRef.value, CliOAuthResumeTarget.McpAdd("rec-mcp")), reconnect.cursor)
        assertTrue(oauthReconnect.releasedRefs.isEmpty(), "Segment reconnect must NOT release pending OAuth attempt")
        assertEquals(1, oauthReconnect.settingsCasCount)
        assertEquals(1, oauthReconnect.startedTargets.size)

        // Complete the attempt and reconnect with the server-issued cursor.
        recState.value = OAuthAttemptState.Committed
        val seg2 = assertIs<CliResult.Stream>(
            reconnectEngine.execute(operatorContext(CliInvocation.Resume(reconnect.cursor))),
        )
        val seg2Frames = seg2.frames.toList()
        assertEquals(2, seg2Frames.size)
        val stdout = assertIs<CliStreamFrame.Stdout>(seg2Frames[0])
        assertEquals("rec-mcp", Json.parseToJsonElement(stdout.text).jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals(CliStreamFrame.Exit(0), seg2Frames[1])
        assertEquals(1, oauthReconnect.settingsCasCount, "Reconnect must not re-write BackendSettings")
        assertEquals(1, oauthReconnect.startedTargets.size, "Reconnect must not start a second OAuth attempt")
    }

    test("OAuth SSE stream emits keepalive frames before segment reconnect so idle HTTP connections survive") {
        val oauth = FakeCliOAuthBackend()
        val ref = testAttemptRef(8)
        oauth.nextStarted = OAuthAttemptStarted(
            ref = ref,
            challenge = OAuthChallenge.BrowserRedirect("https://idp.example.test/authorize?state=ka"),
        )
        oauth.statesByRef[ref] = MutableStateFlow<OAuthAttemptState>(OAuthAttemptState.WaitingForCallback)

        val registry = CliHandlers()
        registry.registerCliOAuthCommands(oauth, segmentDuration = 120.milliseconds, keepaliveInterval = 30.milliseconds)
        val engine = CliEngine(registry)

        val frames = assertIs<CliResult.Stream>(
            engine.execute(operatorCtx(listOf("mcp", "login", "ka-mcp"))),
        ).frames.toList()
        assertIs<CliStreamFrame.Stderr>(frames.first())
        assertTrue(frames.any { it == null }, "Expected at least one SSE keepalive frame before reconnect: $frames")
        assertIs<CliStreamFrame.Reconnect>(frames.last())
        assertTrue(oauth.releasedRefs.isEmpty())
    }

    test("mcp login reports failed, expired, cancelled, and rejected start outcomes with exit code 1") {
        val oauth = FakeCliOAuthBackend()
        val engine = buildStreamingEngine(oauth = oauth)

        val refFail = testAttemptRef(6)
        oauth.nextStarted = OAuthAttemptStarted(refFail, OAuthChallenge.BrowserRedirect("https://idp.example.test/auth"))
        oauth.statesByRef[refFail] = MutableStateFlow(OAuthAttemptState.Failed(OAuthAttemptFailureReason.ProviderDenied))
        val failFrames = assertIs<CliResult.Stream>(engine.execute(operatorCtx(listOf("mcp", "login", "srv")))).frames.toList()
        assertContains(assertIs<CliStreamFrame.Stderr>(failFrames[1]).text, "ProviderDenied")
        assertEquals(CliStreamFrame.Exit(1), failFrames[2])

        oauth.startRejection = BusinessErrorCode.OAUTH_BUSY
        val busyFrames = assertIs<CliResult.Stream>(engine.execute(operatorCtx(listOf("mcp", "login", "srv")))).frames.toList()
        assertContains(assertIs<CliStreamFrame.Stderr>(busyFrames[0]).text, "already active")
        assertEquals(CliStreamFrame.Exit(1), busyFrames[1])
    }

    // =========================================================================
    // 2. kodex image: Daemon VFS requests and path-only output
    // ==========================================================================

    test("kodex image uses explicit destination, recognizes Windows drives and per-file environments, and returns the saved path") {
        val core = FakeCliCoreBackend()
        val defaultId = EnvironmentId("env-raw-1")
        val referenceId = EnvironmentId("reference-env")
        core.environments += core.environments.first { it.environmentId == defaultId }.copy(
            environmentId = referenceId, displayName = "reference",
        )
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val windowsPath = "C:\\Images\\ref.png"
        val files = RecordingCliMediaFiles { _, path, _ -> if (path == windowsPath) png else jpeg }
        var captured: ImageGenToolArguments? = null
        val engine = buildStreamingEngine(media = CliMediaGateway(core, files), image = CliImageBackend { agent, args ->
            assertEquals(AgentId(42), agent)
            captured = args
            GeneratedImagePayload("AQID")
        })
        val result = assertIs<CliResult.Text>(engine.execute(operatorCtx(listOf(
            "image", "-p", "edit", "-a", "42", "-e", "reference",
            "-i", windowsPath, "-i", "workstation:input.jpg", "-i", "c:/Images/slash.png",
        ))))
        assertEquals(0, result.exitCode)
        assertEquals(
            listOf(referenceId to windowsPath, defaultId to "input.jpg", referenceId to "c:/Images/slash.png"),
            files.reads.map { it.target.environmentId to it.path },
        )
        assertTrue(files.reads.all { it.target.workingDirectory == "~" })
        assertEquals(listOf(10L * 1024 * 1024, 10L * 1024 * 1024 - png.size, 10L * 1024 * 1024 - png.size - jpeg.size),
            files.reads.map { it.maxBytes })
        val arguments = assertNotNull(captured)
        assertNull(arguments.referencedImagePaths)
        assertEquals(listOf("image/png", "image/jpeg", "image/jpeg"), arguments.referencedImages.map { it.mimeType })
        val saved = files.writes.single()
        assertEquals(referenceId, saved.target.environmentId)
        assertTrue(saved.path.startsWith("media/generated/global/") && saved.path.endsWith("-image.png"))
        assertContentEquals(byteArrayOf(1, 2, 3), saved.bytes)
        assertEquals("/daemon-kodex-home/${saved.path}\n", result.body)
    }

    test("kodex image uses the sole online environment and bounds VFS reads before generation") {
        val core = FakeCliCoreBackend()
        val files = RecordingCliMediaFiles { _, _, _ -> null }
        var backendCalls = 0
        val engine = buildStreamingEngine(media = CliMediaGateway(core, files), image = CliImageBackend { _, _ ->
            backendCalls++
            GeneratedImagePayload("AQID")
        })
        suspend fun run(vararg args: String) = assertIs<CliResult.Text>(engine.execute(operatorCtx(args.toList())))
        assertEquals(0, run("image", "-p", "generate").exitCode)
        assertEquals("env-raw-1", files.writes.single().target.environmentId.value)
        assertEquals("~", files.writes.single().target.workingDirectory)
        val tooLarge = run("image", "-p", "edit", "-i", "large.png")
        assertEquals(2, tooLarge.exitCode)
        assertContains(tooLarge.body, "combined")
        assertEquals(10L * 1024 * 1024, files.reads.single().maxBytes)
        val tooMany = run("image", "-p", "edit", *List(CliImageMaxReferenceImages + 1) {
            listOf("-i", "image-$it.png")
        }.flatten().toTypedArray())
        assertEquals(2, tooMany.exitCode)
        assertEquals(1, files.reads.size)
        assertEquals(1, backendCalls)
        core.environments.clear()
        val offline = run("image", "-p", "generate")
        assertEquals(HttpStatusCode.ServiceUnavailable, offline.status)
        assertContains(offline.body, "No online execution environment")
    }

    test("kodex image --gif forwards GIF options, validates flags, and emits image.gif") {
        val gifBytes = "GIF89a\u0001\u0000\u0001\u0000".encodeToByteArray()
        val capturedArgs = mutableListOf<ImageGenToolArguments>()
        val imageBackend = CliImageBackend { _, args ->
            capturedArgs += args
            GeneratedImagePayload(
                base64 = Base64.Default.encode(gifBytes),
                mimeType = "image/gif",
            )
        }
        val files = RecordingCliMediaFiles()
        val engine = buildStreamingEngine(image = imageBackend, media = CliMediaGateway(FakeCliCoreBackend(), files))

        // 1. --gif with defaults
        val defaultOutput = assertIs<CliResult.Text>(
            engine.execute(operatorCtx(listOf("image", "-p", "spinning coin", "--gif"))),
        )
        assertTrue(defaultOutput.body.trim().endsWith("-image.gif"))
        assertContentEquals(gifBytes, files.writes.single().bytes)
        assertEquals(ImageGifOptions(), capturedArgs.last().gif)

        val customOutput = assertIs<CliResult.Text>(engine.execute(operatorCtx(
            listOf("image", "-p", "wave", "--gif", "--frame-count", "12", "--frame-duration-ms", "120"),
        )))
        assertTrue(customOutput.body.trim().endsWith("-image.gif"))
        assertEquals(ImageGifOptions(frameCount = 12, frameDurationMs = 120), capturedArgs.last().gif)

        // 3. Invalid GIF flag usage -> rejected with exit 2 and zero additional backend calls
        val callsBefore = capturedArgs.size
        val rejectedInvocations = listOf(
            listOf("image", "-p", "wave", "--frame-count", "8"),
            listOf("image", "-p", "wave", "--frame-duration-ms", "200"),
            listOf("image", "-p", "wave", "--gif", "--frame-count", "1"),
            listOf("image", "-p", "wave", "--gif", "--frame-count", "17"),
            listOf("image", "-p", "wave", "--gif", "--frame-count", "abc"),
            listOf("image", "-p", "wave", "--gif", "--frame-duration-ms", "10"),
            listOf("image", "-p", "wave", "--gif", "--frame-duration-ms", "2001"),
        )
        for (argv in rejectedInvocations) {
            val rejected = assertIs<CliResult.Text>(engine.execute(operatorCtx(argv)))
            assertEquals(2, rejected.exitCode, "Expected usage error for $argv")
        }
        assertEquals(callsBefore, capturedArgs.size)
    }

    // =========================================================================
    // 3. kodex agent sql: dedicated RO pool only, single statement, budgets, private tables
    // =========================================================================

    test("kodex agent sql refuses query with UNAVAILABLE when read-only pool is missing and NEVER falls back to write pool") {
        val sqlBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = false)
        val engine = buildStreamingEngine(sql = sqlBackend)

        val missingPool = assertIs<CliResult.Text>(
            engine.execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = "SELECT agent_id FROM agents")),
        )
        assertEquals(1, missingPool.exitCode)
        assertEquals(HttpStatusCode.ServiceUnavailable, missingPool.status)
        assertEquals(0, sqlBackend.queryCalls, "Must NEVER invoke query or fall back to write pool when read-only pool is absent")
        val decoded = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), missingPool.body)
        assertEquals(AgentSqlError.UNAVAILABLE, decoded.error?.code)
        assertContains(decoded.error!!.message, "kodex_sql_ro")
    }

    test("kodex agent sql blocks write statements, multi-statements, and internal event/outbox tables while allowing safe read queries") {
        assertEquals(
            (CorePrivateTables + CorePrivateSequences + CloudAuthTables.map { it.tableName }).mapTo(LinkedHashSet()) { it.lowercase() },
            AgentSqlPrivateRelations,
        )
        val sqlBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = true)
        val engine = buildStreamingEngine(sql = sqlBackend)

        // --schema excludes internal event/outbox/scheduler/auth tables
        val schemaResp = assertIs<CliResult.Text>(engine.execute(operatorCtx(listOf("agent", "sql", "--schema"))))
        assertEquals(0, schemaResp.exitCode)
        val schema = AgentSqlResultJson.decodeFromString(AgentSqlSchemaResult.serializer(), schemaResp.body)
        val relationNames = schema.relations.map { it.name }.toSet()
        assertTrue("agents" in relationNames)
        assertTrue(AgentSqlPrivateRelations.none { it in relationNames })

        // Write statements & data-modifying CTEs -> DENIED
        val writeQueries = listOf(
            "DELETE FROM agents",
            "INSERT INTO agents (agent_id) VALUES (99)",
            "UPDATE agents SET completed = true",
            "DROP TABLE agents",
            "WITH x AS (DELETE FROM agents RETURNING *) SELECT * FROM x",
            "SET TRANSACTION READ WRITE",
        )
        for (q in writeQueries) {
            val res = assertIs<CliResult.Text>(engine.execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = q)))
            assertEquals(1, res.exitCode, "Expected failure for: $q")
            val parsed = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), res.body)
            assertEquals(AgentSqlError.DENIED, parsed.error?.code, "Expected DENIED for: $q")
        }

        // Internal event/scheduler/outbox/auth tables -> DENIED (both bare and schema/double-quoted)
        val privateTableQueries = listOf(
            "SELECT * FROM scheduled_jobs",
            "SELECT * FROM dynamic_events",
            "SELECT * FROM event_awaits",
            "SELECT * FROM event_interests",
            "SELECT * FROM scheduler_ticket_seq",
            "SELECT * FROM terminal_ref_seq",
            "SELECT * FROM event_await_id_seq",
            "SELECT * FROM sessions",
            "SELECT * FROM schedules",
            "SELECT * FROM pg_wakeup_outbox",
            """SELECT * FROM "public"."pg_wakeup_outbox"""",
            "SELECT count(*) FROM public.dynamic_events",
            """SELECT * FROM "public"."scheduled_jobs"""",
        ) + CloudAuthTables.map { "SELECT * FROM ${it.tableName}" }
        for (q in privateTableQueries) {
            val res = assertIs<CliResult.Text>(engine.execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = q)))
            assertEquals(1, res.exitCode, "Expected failure for: $q")
            val parsed = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), res.body)
            assertEquals(AgentSqlError.DENIED, parsed.error?.code, "Expected DENIED for: $q")
        }

        // Multi-statement & oversized input -> INVALID_INPUT
        val invalidInputs = listOf(
            "SELECT 1; SELECT 2",
            "SELECT 1; DELETE FROM agents",
            "   -- only a comment",
            "SELECT '\u0000'",
            "SELECT '" + "a".repeat(AgentSqlInputBytes + 1) + "'",
        )
        for (q in invalidInputs) {
            val res = assertIs<CliResult.Text>(engine.execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = q)))
            assertEquals(1, res.exitCode)
            val parsed = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), res.body)
            assertEquals(AgentSqlError.INVALID_INPUT, parsed.error?.code)
        }
        assertEquals(0, sqlBackend.queryCalls, "Blocked queries must never reach backend pool")

        // Legitimate read-only queries with trailing semicolon, comments, and keywords inside string literals succeed
        val validQuery = """
            -- read-only query with string literals mentioning blocked words
            SELECT agent_id FROM agents WHERE cwd_path <> 'delete; dynamic_events' /* ok */ ;
        """.trimIndent()
        val okOp = assertIs<CliResult.Text>(engine.execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = validQuery)))
        assertEquals(0, okOp.exitCode)
        val okAgent = assertIs<CliResult.Text>(
            engine.execute(agentContext(FakeCliCoreBackend.SampleHost, listOf("agent", "sql", "--stdin"), stdin = validQuery)),
        )
        assertEquals(0, okAgent.exitCode)
        assertEquals(2, sqlBackend.queryCalls)
    }

    test("kodex agent sql enforces 1000ms deadline timeout, 1000-row cap, and 1 MiB byte truncation budget") {
        // 1. Timeout enforcement
        val slowBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = true) {
            delay(500)
            AgentSqlQueryResult(elapsedMillis = 500, columns = listOf("x"), rows = emptyList(), truncated = false, engine = "postgresql")
        }
        val timeoutRegistry = CliHandlers().apply {
            registerCliAgentSqlCommand(
                backend = slowBackend,
                queryDeadline = 50.milliseconds,
                outerTimeoutGrace = 10.milliseconds,
            )
        }
        val timeoutRes = assertIs<CliResult.Text>(
            CliEngine(timeoutRegistry).execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = "SELECT 1")),
        )
        assertEquals(1, timeoutRes.exitCode)
        val timeoutParsed = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), timeoutRes.body)
        assertEquals(AgentSqlError.TIMEOUT, timeoutParsed.error?.code)

        // 2. 1000-row cap + 1 MiB byte truncation enforcement
        val bigPayload = "x".repeat(4096)
        val oversizedResult = AgentSqlQueryResult(
            elapsedMillis = 12,
            columns = listOf("payload"),
            rows = List(500) { listOf(JsonPrimitive(bigPayload)) }, // ~2 MiB > 1 MiB
            truncated = false,
            engine = "postgresql",
        )
        val bigBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = true) { oversizedResult }
        val bigEngine = buildStreamingEngine(sql = bigBackend)
        val clippedRes = assertIs<CliResult.Text>(
            bigEngine.execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = "SELECT payload_json FROM agent_commits")),
        )
        assertEquals(0, clippedRes.exitCode)
        val bodyWithoutNewline = clippedRes.body.removeSuffix("\n")
        assertTrue(
            bodyWithoutNewline.encodeToByteArray().size <= AgentSqlResultBytes,
            "Encoded JSON must stay <= 1 MiB (actual ${bodyWithoutNewline.encodeToByteArray().size})",
        )
        val clippedParsed = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), clippedRes.body)
        assertEquals(true, clippedParsed.truncated)
        val clippedRows = assertNotNull(clippedParsed.rows)
        assertTrue(clippedRows.isNotEmpty() && clippedRows.size < 500)

        // 3. Direct row cap at 1000 rows
        val cappedByRows = enforceAgentSqlResultBudget(
            result = AgentSqlQueryResult(
                elapsedMillis = 5,
                columns = listOf("id"),
                rows = List(AgentSqlResultRows) { listOf(JsonPrimitive(it)) },
                truncated = false,
                engine = "postgresql",
            ),
            maxRows = 10,
            maxBytes = AgentSqlResultBytes,
        )
        assertEquals(10, cappedByRows.rows?.size)
        assertEquals(true, cappedByRows.truncated)

        // 4. Single row exceeding 1 MiB -> VALUE_TOO_LARGE
        val hugeSingleRow = enforceAgentSqlResultBudget(
            result = AgentSqlQueryResult(
                elapsedMillis = 3,
                columns = listOf("blob"),
                rows = listOf(listOf(JsonPrimitive("z".repeat(AgentSqlResultBytes + 64)))),
                truncated = false,
                engine = "postgresql",
            ),
        )
        assertEquals(AgentSqlError.VALUE_TOO_LARGE, hugeSingleRow.error?.code)

        // 5. CLI flag validation (--stdin / --schema mutual exclusion & required)
        val bothFlags = assertIs<CliResult.Text>(
            bigEngine.execute(operatorCtx(listOf("agent", "sql", "--stdin", "--schema"), stdin = "SELECT 1")),
        )
        assertEquals(2, bothFlags.exitCode)
        val neitherFlag = assertIs<CliResult.Text>(bigEngine.execute(operatorCtx(listOf("agent", "sql"))))
        assertEquals(2, neitherFlag.exitCode)
    }

    test("provider login segment reconnect preserves --relogin and mcp add --oauth handles --disabled and rejects stdio") {
        val oauth = FakeCliOAuthBackend()
        val ref = testAttemptRef(7)
        val state = MutableStateFlow<OAuthAttemptState>(OAuthAttemptState.WaitingForCallback)
        oauth.nextStarted = OAuthAttemptStarted(
            ref = ref,
            challenge = OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "RELG-5555"),
        )
        oauth.statesByRef[ref] = state

        val engine = buildStreamingEngine(oauth = oauth, oauthSegmentDuration = 40.milliseconds)

        // Segment 1 times out and emits a reconnect cursor targeting the existing provider.
        val seg1Frames = assertIs<CliResult.Stream>(
            engine.execute(operatorCtx(listOf("provider", "login", "--relogin", "prov-42"))),
        ).frames.toList()
        assertEquals(2, seg1Frames.size)
        assertContains(assertIs<CliStreamFrame.Stderr>(seg1Frames[0]).text, "RELG-5555")
        val reconnect = assertIs<CliStreamFrame.Reconnect>(seg1Frames[1])
        assertEquals(CliResumeCursor.OAuthAttempt(ref.value, CliOAuthResumeTarget.ProviderLogin("prov-42")), reconnect.cursor)
        assertTrue(oauth.releasedRefs.isEmpty())

        // Segment 2 resumes same attempt without restarting
        state.value = OAuthAttemptState.Committed
        val seg2Frames = assertIs<CliResult.Stream>(engine.execute(operatorContext(CliInvocation.Resume(reconnect.cursor)))).frames.toList()
        val stdoutJson = Json.parseToJsonElement(assertIs<CliStreamFrame.Stdout>(seg2Frames[0]).text).jsonObject
        assertEquals("committed", stdoutJson["status"]?.jsonPrimitive?.content)
        assertEquals("prov-42", stdoutJson["relogin_provider_id"]?.jsonPrimitive?.content)
        assertEquals(CliStreamFrame.Exit(0), seg2Frames[1])
        assertEquals(1, oauth.startedTargets.size)

        // mcp add --oauth --disabled saves server disabled without starting OAuth attempt
        val disabledAdd = assertIs<CliResult.Text>(
            engine.execute(
                operatorCtx(
                    listOf("mcp", "add", "later-mcp", "--url", "https://later.example.test/mcp", "--oauth", "--disabled"),
                ),
            ),
        )
        assertEquals(0, disabledAdd.exitCode)
        val disabledJson = Json.parseToJsonElement(disabledAdd.body).jsonObject
        assertEquals(false, disabledJson["enabled"]?.jsonPrimitive?.boolean)
        assertEquals(true, disabledJson["oauth_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(1, oauth.startedTargets.size, "--disabled must not start OAuth login immediately")

        // mcp add --oauth with stdio flags is rejected
        val stdioOAuth = assertIs<CliResult.Text>(
            engine.execute(operatorCtx(listOf("mcp", "add", "bad-stdio", "--env", "box", "--command", "mcp", "--oauth"))),
        )
        assertEquals(2, stdioOAuth.exitCode)
    }

    test("OAuth uses SSE while image generation returns only the saved path") {
        val oauth = FakeCliOAuthBackend()
        val ref = testAttemptRef(8)
        oauth.nextStarted = OAuthAttemptStarted(
            ref = ref,
            challenge = OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "HTTP-7777"),
        )
        oauth.statesByRef[ref] = MutableStateFlow(OAuthAttemptState.Committed)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x33)
        val imageBackend = CliImageBackend { _, _ ->
            GeneratedImagePayload(base64 = Base64.Default.encode(pngBytes), mimeType = "image/png")
        }
        val sqlBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = false)
        val engine = buildStreamingEngine(oauth = oauth, image = imageBackend, sql = sqlBackend)

        // 1. OAuth SSE frames encode & decode cleanly via CliWireProtocol
        val oauthFrames = assertIs<CliResult.Stream>(engine.execute(operatorCtx(listOf("provider", "login")))).frames.toList()
        val encodedOAuth = oauthFrames.map { CliWireProtocol.encodeSseFrame(checkNotNull(it)) }
        assertContains(encodedOAuth[0], "event: stderr\n")
        assertContains(encodedOAuth[0], "HTTP-7777")
        assertContains(encodedOAuth[1], "event: stdout\n")
        assertContains(encodedOAuth[2], "event: exit\n")
        for ((index, raw) in encodedOAuth.withIndex()) {
            val lines = raw.trimEnd().lines()
            val event = lines[0].removePrefix("event: ")
            val data = lines[1].removePrefix("data: ")
            assertEquals(oauthFrames[index], CliWireProtocol.decodeSseEvent(event, data))
        }

        val image = assertIs<CliResult.Text>(
            engine.execute(operatorCtx(listOf("image", "-p", "draw a cat"))),
        )
        assertEquals(0, image.exitCode)
        assertTrue(image.body.trim().endsWith("-image.png"))
        assertFalse(Base64.Default.encode(pngBytes) in image.body)

        // 3. Agent SQL missing RO pool returns 503 + exit code 1 + UNAVAILABLE JSON
        val sqlResp = assertIs<CliResult.Text>(
            engine.execute(operatorCtx(listOf("agent", "sql", "--stdin"), stdin = "SELECT 1")),
        )
        assertEquals(HttpStatusCode.ServiceUnavailable, sqlResp.status)
        assertEquals(1, sqlResp.exitCode)
        assertContains(sqlResp.body, "UNAVAILABLE")
    }
}

// =============================================================================
// Test Fixtures
// =============================================================================

private fun testAttemptRef(seed: Int): AttemptRef = AttemptRef(
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(ByteArray(16) { seed.toByte() }),
)

private fun buildStreamingEngine(
    oauth: CliOAuthBackend = FakeCliOAuthBackend(),
    oauthSegmentDuration: Duration? = null,
    image: CliImageBackend = CliImageBackend { _, _ -> GeneratedImagePayload("AQID") },
    media: CliMediaGateway = CliMediaGateway(FakeCliCoreBackend(), RecordingCliMediaFiles()),
    sql: CliAgentSqlBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = true),
): CliEngine {
    val registry = CliHandlers()
    registry.registerCliOAuthCommands(oauth, segmentDuration = oauthSegmentDuration)
    registry.registerCliImageCommand(media, image)
    registry.registerCliAgentSqlCommand(sql)
    return CliEngine(registry)
}

private fun operatorCtx(
    args: List<String>,
    stdin: String? = null,
): CliContext = CliContext(
    identity = CallerIdentity.OperatorBearer(
        BusinessCredential(BusinessCredentialKey.Device("op-test"), null, null) { true },
    ),
    request = CliInvocation.Command(args = args, tty = false, stdin = stdin),
)

private class FakeCliOAuthBackend(
    override val publicBackendUrl: String? = "https://cloud.example.test",
    initialSettings: BackendSettings = defaultBackendSettings(),
) : CliOAuthBackend {
    var settings: BackendSettings = initialSettings
    var settingsCasCount: Int = 0
    val startedTargets = CopyOnWriteArrayList<OAuthTarget>()
    val releasedRefs = CopyOnWriteArrayList<AttemptRef>()
    var nextStarted: OAuthAttemptStarted = OAuthAttemptStarted(
        ref = testAttemptRef(99),
        challenge = OAuthChallenge.DeviceCode("https://auth.example.test/device", "CODE-0001"),
    )
    var startRejection: BusinessErrorCode? = null
    val statesByRef = mutableMapOf<AttemptRef, MutableStateFlow<OAuthAttemptState>>()

    override suspend fun getSettings(): BackendSettings = settings

    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
        if (settings != expect) return false
        settings = update
        settingsCasCount++
        return true
    }

    override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted {
        startRejection?.let { throw BusinessRejected(it) }
        startedTargets += target
        return nextStarted
    }

    override suspend fun validateOAuthResume(ref: AttemptRef, target: CliOAuthResumeTarget) {
        if (ref !in statesByRef) throw BusinessRejected(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE)
    }

    override suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState =
        statesByRef[ref]?.value ?: throw BusinessRejected(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE)

    override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> =
        statesByRef[ref]?.filterNotNull()
            ?: throw BusinessRejected(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE)

    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) {
        releasedRefs += ref
        statesByRef[ref]?.value = OAuthAttemptState.Cancelled
    }
}

private class FakeCliAgentSqlBackend(
    override val hasReadOnlyPool: Boolean,
    private val onQuery: suspend (String) -> AgentSqlQueryResult = {
        AgentSqlQueryResult(
            elapsedMillis = 1L,
            columns = listOf("agent_id"),
            rows = listOf(listOf(JsonPrimitive(1))),
            truncated = false,
            engine = "postgresql",
        )
    },
) : CliAgentSqlBackend {
    var queryCalls: Int = 0

    override suspend fun query(sql: String): AgentSqlQueryResult {
        queryCalls++
        return onQuery(sql)
    }

    override suspend fun schema(): AgentSqlSchemaResult = AgentSqlSchemaResult(
        relations = listOf(
            AgentSqlRelation(
                name = "agents",
                derived = false,
                columns = listOf(AgentSqlColumn("agent_id", "INTEGER", false)),
                primaryKey = listOf("agent_id"),
                indices = emptyList(),
            ),
            // Deliberately include internal tables to verify CLI schema sanitization strips all of them
            AgentSqlRelation(
                name = "pg_wakeup_outbox",
                derived = false,
                columns = listOf(AgentSqlColumn("id", "BIGINT", false)),
                primaryKey = listOf("id"),
                indices = emptyList(),
            ),
            AgentSqlRelation(
                name = "scheduled_jobs",
                derived = false,
                columns = listOf(AgentSqlColumn("kind", "TEXT", false)),
                primaryKey = listOf("kind"),
                indices = emptyList(),
            ),
            AgentSqlRelation(
                name = "dynamic_events",
                derived = false,
                columns = listOf(AgentSqlColumn("event_id", "TEXT", false)),
                primaryKey = listOf("event_id"),
                indices = emptyList(),
            ),
            AgentSqlRelation(
                name = "event_awaits",
                derived = false,
                columns = listOf(AgentSqlColumn("await_id", "BIGINT", false)),
                primaryKey = listOf("await_id"),
                indices = emptyList(),
            ),
            AgentSqlRelation(
                name = "event_interests",
                derived = false,
                columns = listOf(AgentSqlColumn("event_id", "TEXT", false)),
                primaryKey = listOf("event_id"),
                indices = emptyList(),
            ),
        ),
        functions = listOf("count"),
        payloadPaths = emptyMap(),
        examples = emptyList(),
        engine = "postgresql",
    )
}
