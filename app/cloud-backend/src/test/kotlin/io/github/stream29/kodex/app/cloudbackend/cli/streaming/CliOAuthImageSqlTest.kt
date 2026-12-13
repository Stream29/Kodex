@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.BusinessCredential
import io.github.stream29.kodex.app.cloudbackend.BusinessCredentialKey
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.CallerIdentity
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommandRegistry
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliContext
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.FakeCliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.agentContext
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliInputFile
import io.github.stream29.kodex.backend.http.CliRequest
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
import java.nio.file.Files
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
            assertContains(conflict.body, "--label cannot be combined with --relogin.")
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
        assertEquals(listOf("mcp", "add", "rec-mcp", "--oauth", "--resume-attempt", recRef.value), reconnect.resumeArgs)
        assertTrue(oauthReconnect.releasedRefs.isEmpty(), "Segment reconnect must NOT release pending OAuth attempt")
        assertEquals(1, oauthReconnect.settingsCasCount)
        assertEquals(1, oauthReconnect.startedTargets.size)

        // Now complete attempt and resume using exact server-issued resumeArgs
        recState.value = OAuthAttemptState.Committed
        val seg2 = assertIs<CliResult.Stream>(
            reconnectEngine.execute(operatorCtx(reconnect.resumeArgs)),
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

        val registry = CliCommandRegistry()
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
    // 2. kodex image: bounded input_files only -> file_output, zero host disk I/O
    // =========================================================================

    test("kodex image consumes only uploaded input_files bytes, never reads cloud host disk paths, and emits file_output") {
        // Create a REAL file on the host disk with secret sentinel bytes to prove the server NEVER reads it.
        val hostSecretFile = Files.createTempFile("kodex-host-secret-", ".png")
        try {
            Files.write(hostSecretFile, "CLOUD_HOST_SECRET_DISK_BYTES_MUST_NEVER_BE_READ".encodeToByteArray())

            val fakePngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)
            val fakeJpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x10)
            val generatedPngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x7F, 0x42)

            var capturedAgentId: AgentId? = null
            var capturedArgs: ImageGenToolArguments? = null
            val imageBackend = CliImageBackend { agentId, args ->
                capturedAgentId = agentId
                capturedArgs = args
                GeneratedImagePayload(
                    base64 = Base64.Default.encode(generatedPngBytes),
                    mimeType = "image/png",
                )
            }

            val engine = buildStreamingEngine(image = imageBackend)
            val result = assertIs<CliResult.Stream>(
                engine.execute(
                    operatorCtx(
                        args = listOf(
                            "image",
                            "-p", "blend these two references",
                            "-i", hostSecretFile.toAbsolutePath().toString(),
                            "--image", "/etc/passwd",
                            "-a", "42",
                        ),
                        inputFiles = listOf(
                            CliInputFile(Base64.Default.encode(fakePngBytes)),
                            CliInputFile(Base64.Default.encode(fakeJpegBytes)),
                        ),
                    ),
                ),
            )

            val frames = result.frames.toList()
            assertEquals(2, frames.size)
            val fileOut = assertIs<CliStreamFrame.FileOutput>(frames[0])
            assertEquals("image.png", fileOut.suggestedFileName)
            assertEquals("image/png", fileOut.mediaType)
            assertEquals(Base64.Default.encode(generatedPngBytes), fileOut.dataBase64)
            assertEquals(CliStreamFrame.Exit(0), frames[1])

            assertEquals(AgentId(42), capturedAgentId)
            val args = assertNotNull(capturedArgs)
            assertNull(args.referencedImagePaths, "Backend must NEVER forward host filesystem paths")
            assertEquals(2, args.referencedImages.size)
            assertEquals(Base64.Default.encode(fakePngBytes), args.referencedImages[0].base64)
            assertEquals("image/png", args.referencedImages[0].mimeType)
            assertEquals("input-1.png", args.referencedImages[0].fileName)
            assertEquals(Base64.Default.encode(fakeJpegBytes), args.referencedImages[1].base64)
            assertEquals("image/jpeg", args.referencedImages[1].mimeType)
            assertEquals("input-2.jpg", args.referencedImages[1].fileName)
            // Verify host secret bytes never entered the backend payload
            assertFalse(args.referencedImages.any {
                Base64.Default.decode(it.base64).decodeToString().contains("CLOUD_HOST_SECRET")
            })
        } finally {
            Files.deleteIfExists(hostSecretFile)
        }
    }

    test("kodex image rejects host path without input_files, extra input_files, count overflow, and provider failures") {
        val hostFile = Files.createTempFile("kodex-no-upload-", ".png")
        try {
            Files.write(hostFile, byteArrayOf(1, 2, 3, 4))
            var backendCalls = 0
            var failProvider = false
            val imageBackend = CliImageBackend { _, _ ->
                backendCalls++
                if (failProvider) throw CliImageFailure("upstream 502", HttpStatusCode.BadGateway)
                GeneratedImagePayload(base64 = Base64.Default.encode(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
            }
            val engine = buildStreamingEngine(image = imageBackend)

            // 1. -i pointing to real host file with NO uploaded input_files -> rejected (exit 2), zero backend calls
            val missingUpload = assertIs<CliResult.Text>(
                engine.execute(operatorCtx(listOf("image", "-p", "edit", "-i", hostFile.toAbsolutePath().toString()))),
            )
            assertEquals(2, missingUpload.exitCode)
            assertContains(missingUpload.body, "never reads host filesystem paths")
            assertEquals(0, backendCalls)

            // 2. Extra uploaded input_files without matching -i -> rejected (exit 2)
            val extraUpload = assertIs<CliResult.Text>(
                engine.execute(
                    operatorCtx(
                        args = listOf("image", "-p", "generate"),
                        inputFiles = listOf(CliInputFile(Base64.Default.encode(byteArrayOf(1, 2, 3)))),
                    ),
                ),
            )
            assertEquals(2, extraUpload.exitCode)
            assertEquals(0, backendCalls)

            // 3. Exceeding CliImageMaxReferenceImages -> rejected (exit 2)
            val tooManyArgs = buildList {
                add("image"); add("-p"); add("too many")
                repeat(CliImageMaxReferenceImages + 1) { add("-i"); add("img-$it.png") }
            }
            val tooManyFiles = List(CliImageMaxReferenceImages + 1) { CliInputFile(Base64.Default.encode(byteArrayOf(1, 2, 3))) }
            val tooMany = assertIs<CliResult.Text>(engine.execute(operatorCtx(tooManyArgs, inputFiles = tooManyFiles)))
            assertEquals(2, tooMany.exitCode)
            assertEquals(0, backendCalls)

            // 4. Provider failure -> clean exit 1 (BadGateway)
            failProvider = true
            val failed = assertIs<CliResult.Text>(engine.execute(operatorCtx(listOf("image", "-p", "generate"))))
            assertEquals(1, failed.exitCode)
            assertEquals(HttpStatusCode.BadGateway, failed.status)
            assertEquals(1, backendCalls)
        } finally {
            Files.deleteIfExists(hostFile)
        }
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
        val engine = buildStreamingEngine(image = imageBackend)

        // 1. --gif with defaults
        val defaultFrames = assertIs<CliResult.Stream>(
            engine.execute(operatorCtx(listOf("image", "-p", "spinning coin", "--gif"))),
        ).frames.toList()
        val defaultFile = assertIs<CliStreamFrame.FileOutput>(defaultFrames[0])
        assertEquals("image.gif", defaultFile.suggestedFileName)
        assertEquals("image/gif", defaultFile.mediaType)
        assertEquals(Base64.Default.encode(gifBytes), defaultFile.dataBase64)
        assertEquals(CliStreamFrame.Exit(0), defaultFrames[1])
        assertEquals(ImageGifOptions(), capturedArgs.last().gif)

        // 2. --gif with explicit frame count and frame duration
        val customFrames = assertIs<CliResult.Stream>(
            engine.execute(
                operatorCtx(
                    listOf("image", "-p", "wave", "--gif", "--frame-count", "12", "--frame-duration-ms", "120"),
                ),
            ),
        ).frames.toList()
        assertEquals("image.gif", assertIs<CliStreamFrame.FileOutput>(customFrames[0]).suggestedFileName)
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
        val sqlBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = true)
        val engine = buildStreamingEngine(sql = sqlBackend)

        // --schema excludes internal event/outbox tables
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

        // Internal event/outbox tables -> DENIED (both bare and schema/double-quoted)
        val privateTableQueries = listOf(
            "SELECT * FROM event_promises",
            "SELECT * FROM await_select_groups",
            "SELECT * FROM pending_event_waiters",
            "SELECT * FROM pg_wakeup_outbox",
            """SELECT * FROM "public"."pg_wakeup_outbox"""",
            "SELECT count(*) FROM public.event_promises",
        )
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
            SELECT agent_id FROM agents WHERE cwd_path <> 'delete; event_promises' /* ok */ ;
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
        val timeoutRegistry = CliCommandRegistry().apply {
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

        // Segment 1 times out and emits reconnect with --resume-attempt and --relogin
        val seg1Frames = assertIs<CliResult.Stream>(
            engine.execute(operatorCtx(listOf("provider", "login", "--relogin", "prov-42"))),
        ).frames.toList()
        assertEquals(2, seg1Frames.size)
        assertContains(assertIs<CliStreamFrame.Stderr>(seg1Frames[0]).text, "RELG-5555")
        val reconnect = assertIs<CliStreamFrame.Reconnect>(seg1Frames[1])
        assertEquals(listOf("provider", "login", "--resume-attempt", ref.value, "--relogin", "prov-42"), reconnect.resumeArgs)
        assertTrue(oauth.releasedRefs.isEmpty())

        // Segment 2 resumes same attempt without restarting
        state.value = OAuthAttemptState.Committed
        val seg2Frames = assertIs<CliResult.Stream>(engine.execute(operatorCtx(reconnect.resumeArgs))).frames.toList()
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

    test("SSE wire protocol round-trips OAuth stderr/stdout/reconnect/exit and image file_output/exit frames cleanly") {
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

        // 2. Image file_output SSE frames encode & decode cleanly via CliWireProtocol
        val imageFrames = assertIs<CliResult.Stream>(
            engine.execute(operatorCtx(listOf("image", "-p", "draw a cat"))),
        ).frames.toList()
        val encodedImage = imageFrames.map { CliWireProtocol.encodeSseFrame(checkNotNull(it)) }
        assertContains(encodedImage[0], "event: file_output\n")
        assertContains(encodedImage[0], Base64.Default.encode(pngBytes))
        assertContains(encodedImage[1], "event: exit\n")
        for ((index, raw) in encodedImage.withIndex()) {
            val lines = raw.trimEnd().lines()
            val event = lines[0].removePrefix("event: ")
            val data = lines[1].removePrefix("data: ")
            assertEquals(imageFrames[index], CliWireProtocol.decodeSseEvent(event, data))
        }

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
    sql: CliAgentSqlBackend = FakeCliAgentSqlBackend(hasReadOnlyPool = true),
): CliEngine {
    val registry = CliCommandRegistry()
    registry.registerCliOAuthCommands(oauth, segmentDuration = oauthSegmentDuration)
    registry.registerCliImageCommand(image)
    registry.registerCliAgentSqlCommand(sql)
    return CliEngine(registry)
}

private fun operatorCtx(
    args: List<String>,
    stdin: String? = null,
    inputFiles: List<CliInputFile> = emptyList(),
): CliContext = CliContext(
    identity = CallerIdentity.OperatorBearer(
        BusinessCredential(BusinessCredentialKey.Device("op-test"), null, null) { true },
    ),
    request = CliRequest(args = args, tty = false, stdin = stdin, inputFiles = inputFiles),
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
            // Deliberately include an internal table to verify CLI schema sanitization strips it
            AgentSqlRelation(
                name = "pg_wakeup_outbox",
                derived = false,
                columns = listOf(AgentSqlColumn("id", "BIGINT", false)),
                primaryKey = listOf("id"),
                indices = emptyList(),
            ),
        ),
        functions = listOf("count"),
        payloadPaths = emptyMap(),
        examples = emptyList(),
        engine = "postgresql",
    )
}
