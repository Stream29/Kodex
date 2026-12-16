@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.WorkspaceDirectoryPage
import io.github.stream29.kodex.app.application.contract.WorkspaceEntry
import io.github.stream29.kodex.app.application.contract.WorkspaceEntryKind
import io.github.stream29.kodex.app.application.contract.WorkspaceFileKind
import io.github.stream29.kodex.app.application.contract.WorkspaceFilePayload
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesPort
import io.github.stream29.kodex.app.application.contract.WorkspaceOpenLocalResult
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.WorkspaceFileContentPath
import io.github.stream29.kodex.backend.http.WorkspaceFilePathHeader
import io.github.stream29.kodex.backend.http.WorkspaceFileSizeHeader
import io.github.stream29.kodex.backend.http.WorkspaceFileSha256Header
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry as RpcEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind as RpcEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.await
import kotlinx.serialization.json.JsonPrimitive
import kotlin.js.Promise
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal val browserWorkspaceFilesPortTest by testSuite {
    test("G107 preserves the requested target and all directory entry metadata") {
        val entries = listOf(
            RpcEntry("docs", "/canonical/assets/docs", RpcEntryKind.Directory),
            RpcEntry("large.bin", "/canonical/assets/large.bin", RpcEntryKind.File, sizeBytes = 9_007_199_254_740_993L),
            RpcEntry("outside", "/canonical/assets/outside", RpcEntryKind.Other, isSymlink = true, readable = false),
        )
        val expected = listOf(
            WorkspaceEntry("docs", "/canonical/assets/docs", WorkspaceEntryKind.Directory, null, false, true),
            WorkspaceEntry("large.bin", "/canonical/assets/large.bin", WorkspaceEntryKind.File, 9_007_199_254_740_993L, false, true),
            WorkspaceEntry("outside", "/canonical/assets/outside", WorkspaceEntryKind.Other, null, true, false),
        )
        for (parent in listOf(null, "/canonical")) {
            val canonical = if (parent == null) "/" else "/canonical/assets"
            val fixture = WorkspaceHttpFixture { request ->
                request.assertPost("/api/workspace/entries/list")
                assertEquals(
                    WorkspaceEntriesQuery("device-b", "assets", workingDirectory = "/selected", maxEntries = 3),
                    BusinessJson.decode(WorkspaceEntriesQuery.serializer(), checkNotNull(request.body)),
                )
                val listing = WorkspaceEntriesResult(canonical, parent, entries, true, 17)
                WorkspaceReply(request, BusinessJson.encode(WorkspaceEntriesResult.serializer(), listing))
            }
            assertEquals(
                WorkspaceDirectoryPage(canonical, parent, expected, true, 17),
                fixture.port.listEntries("device-b", "assets", workingDirectory = "/selected", maxEntries = 3),
            )
            assertEquals(1, fixture.requests.size)
        }
    }

    val helloSha256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
    for (expected in listOf(
        WorkspaceFilePayload("/actual/plain.txt", "text/plain", WorkspaceFileKind.Text, 5, textContent = "hello"),
        WorkspaceFilePayload("/actual/README.md", "text/markdown", WorkspaceFileKind.Markdown, 6, textContent = "# Docs"),
        WorkspaceFilePayload("/actual/index.html", "text/html", WorkspaceFileKind.Html, 8, textContent = "<p>Hello"),
        WorkspaceFilePayload("/actual/icon.svg", "image/svg+xml", WorkspaceFileKind.Text, 6, textContent = "<svg/>"),
    )) {
        test("GET classifies the canonical path ${expected.canonicalPath} and preserves UTF-8") {
            val fixture = WorkspaceHttpFixture(fetch = { request ->
                assertEquals("GET $WorkspaceFileContentPath?environmentId=device-a&path=alias&workingDirectory=%2Fselected&maxBytes=8192", requestLine(request))
                fileResponse(expected.canonicalPath, checkNotNull(expected.textContent), WorkspaceFilePathHeader, WorkspaceFileSizeHeader)
            })
            assertEquals(expected, fixture.port.readFile("device-a", "alias", workingDirectory = "/selected", maxBytes = 8192))
        }
    }

    test("image dimensions are checked before raster decoding and fonts retain the original bytes") {
        val gif = "GIF89a".encodeToByteArray() + byteArrayOf(12, 0, 7, 0)
        val image = workspaceFilePreview("/actual/logo.gif", gif, 8192)
        assertEquals(WorkspaceFileKind.Image, image.kind)
        assertContentEquals(gif, image.binaryContent)
        assertEquals(12, image.imageWidth)
        assertEquals(7, image.imageHeight)
        assertEquals(WorkspaceFileKind.UnsupportedBinary, workspaceFilePreview("wrong.png", gif, 8192).kind)
        assertEquals(WorkspaceFileKind.TooLarge, workspaceFilePreview("wide.gif", gif.copyOf().apply { this[7] = 32 }, 8192).kind)
        assertEquals(WorkspaceFileKind.UnsupportedBinary, workspaceFilePreview("binary.txt", byteArrayOf(-1), 8192).kind)
        for ((extension, magic) in mapOf("woff" to "wOFF", "woff2" to "wOF2", "ttf" to "\u0000\u0001\u0000\u0000", "otf" to "OTTO")) {
            val bytes = magic.encodeToByteArray().copyOf(12)
            val font = workspaceFilePreview("/actual/font.$extension", bytes, 8192)
            assertEquals("font/$extension", font.mimeType)
            assertContentEquals(bytes, font.binaryContent)
        }
    }

    test("GET hashes the complete empty file and PUT sends exactly the edited bytes with that CAS") {
        val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val requests = mutableListOf<JsAny>()
        val fixture = WorkspaceHttpFixture(fetch = { request ->
            requests += request
            if (requests.size == 1) fileResponse("/actual/a+b.txt", "", WorkspaceFilePathHeader, WorkspaceFileSizeHeader)
            else savedResponse(WorkspaceFileSha256Header, helloSha256)
        })
        val original = fixture.port.readFile("device-a", "alias")
        assertEquals("", original.textContent)
        assertEquals(empty, original.contentSha256)
        val saved = fixture.port.writeText("device-a", original.canonicalPath, checkNotNull(original.contentSha256), "hello")
        assertEquals(helloSha256, saved.contentSha256)
        assertEquals(2, requests.size)
        assertEquals("PUT $WorkspaceFileContentPath?environmentId=device-a&path=%2Factual%2Fa%2Bb.txt&expectedSha256=$empty", requestLine(requests.last()))
        assertEquals("hello", requestText(requests.last()).await().toString())
    }

    test("G109 uses the captured environment and returns the exact launcher result") {
        for ((started, message) in listOf(true to null, false to "No graphical desktop session.")) {
            val fixture = WorkspaceHttpFixture { request ->
                request.assertPost("/api/workspace/files/open-local", nonReplayable = true)
                assertEquals(
                    WorkspaceFileQuery("device-b", "index.html", workingDirectory = "/selected"),
                    BusinessJson.decode(WorkspaceFileQuery.serializer(), checkNotNull(request.body)),
                )
                val wire = WorkspaceFileOpenLocalResult(started, message)
                WorkspaceReply(request, BusinessJson.encode(WorkspaceFileOpenLocalResult.serializer(), wire))
            }
            assertEquals(
                WorkspaceOpenLocalResult(started, message),
                fixture.port.openLocally("device-b", "index.html", workingDirectory = "/selected"),
            )
            assertEquals(1, fixture.requests.size)
        }
    }

    test("G107 preserves the typed rejection and exact backend diagnostics") {
        val detail = "Directory is not readable."
        val fixture = WorkspaceHttpFixture { request ->
            request.assertPost("/api/workspace/entries/list")
            request.reject(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, detail)
        }
        val failure = assertFailsWith<BusinessCallException> {
            fixture.port.listEntries("device-b", "/outside")
        }
        assertSame(fixture.failures.single(), failure)
        assertEquals("G107", failure.routeId)
        assertEquals(
            BusinessError(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, fixture.requests.single().requestId,
                BusinessEffect.NotApplied, JsonPrimitive(detail)),
            assertIs<BusinessCallFailure.Reported>(failure.failure).error,
        )
        assertContains(failure.message.orEmpty(), detail)
    }

    for (code in listOf(BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.UPGRADE_REQUIRED)) {
        test("GET forwards $code to the same observer and never switches environments") {
            val fixture = WorkspaceHttpFixture(fetch = { request ->
                assertContains(requestLine(request), "environmentId=device-b&path=%2Fselected%2Findex.html")
                val error = BusinessError(code, "file-request", BusinessEffect.NotApplied, JsonPrimitive("File unavailable"))
                errorResponse(BusinessJson.encode(BusinessError.serializer(), error), code.status)
            })
            val failure = assertFailsWith<BusinessCallException> {
                fixture.port.readFile("device-b", "/selected/index.html")
            }
            assertSame(fixture.failures.single(), failure)
            assertEquals(code, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
        }
    }

    test("G109 preserves an unconfirmed transport failure and does not replay the launch") {
        val cause = IllegalStateException("Connection closed before the launcher reply.")
        val fixture = WorkspaceHttpFixture { request ->
            request.assertPost("/api/workspace/files/open-local", nonReplayable = true)
            throw BusinessTransportUnavailable("Open result not received.", cause)
        }
        val failure = assertFailsWith<BusinessCallException> {
            fixture.port.openLocally("device-b", "/selected/index.html")
        }
        assertSame(fixture.failures.single(), failure)
        assertEquals("G109", failure.routeId)
        assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === cause })
        assertEquals(1, fixture.requests.size)
    }
}

@JsFun("(r) => r.method + ' ' + new URL(r.url).pathname + new URL(r.url).search")
private external fun requestLine(request: JsAny): String
@JsFun("(r) => r.text()")
private external fun requestText(request: JsAny): Promise<JsString>
@JsFun("""(path, text, pathKey, sizeKey) => {
    const bytes = new TextEncoder().encode(text);
    return Promise.resolve(new Response(bytes, {headers:{
        'Content-Type':'application/octet-stream', [pathKey]:encodeURIComponent(path), [sizeKey]:String(bytes.length)
    }}));
}""")
private external fun fileResponse(path: String, text: String, pathKey: String, sizeKey: String): Promise<JsAny>
@JsFun("(key, hash) => Promise.resolve(new Response(null, {status:204, headers:{[key]:hash}}))")
private external fun savedResponse(key: String, hash: String): Promise<JsAny>
@JsFun("(text, status) => Promise.resolve(new Response(text, {status, headers:{'Content-Type':'application/json'}}))")
private external fun errorResponse(text: String, status: Int): Promise<JsAny>

private class WorkspaceHttpFixture(
    fetch: (JsAny) -> Promise<JsAny> = { error("Unexpected binary request") },
    private val reply: (BusinessHttpRequest) -> BusinessHttpReply = { error("Unexpected JSON request") },
) : BusinessHttpTransport {
    val requests = mutableListOf<BusinessHttpRequest>()
    val failures = mutableListOf<BusinessCallException>()
    private val http = businessHttpClient("9.8.7", this).withFailureObserver { failures.add(it) }
    val port: WorkspaceFilesPort = BrowserWorkspaceFilesPort(
        httpGlobalBusiness(http),
        BrowserWorkspaceContent("9.8.7", { failures.add(it) }, fetch),
    )

    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        requests += request
        return reply(request)
    }
}

private class WorkspaceReply(request: BusinessHttpRequest, body: String, override val status: Int = 200) : BusinessHttpReply {
    private val bytes = body.encodeToByteArray()
    private var position = 0
    override val contentType = BusinessJsonContentType
    override val requestId = request.requestId

    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
        if (position == bytes.size) return -1
        val count = minOf(length, bytes.size - position)
        bytes.copyInto(destination, offset, position, position + count)
        position += count
        return count
    }

    override fun close() = Unit
}

private fun BusinessHttpRequest.assertPost(path: String, nonReplayable: Boolean = false) {
    assertEquals(BusinessHttpMethod.POST, method)
    assertEquals(path, target)
    assertEquals(nonReplayable, this.nonReplayable)
}

private fun BusinessHttpRequest.reject(code: BusinessErrorCode, message: String): WorkspaceReply {
    val error = BusinessError(code, requestId, BusinessEffect.NotApplied, JsonPrimitive(message))
    return WorkspaceReply(this, BusinessJson.encode(BusinessError.serializer(), error), code.status)
}
