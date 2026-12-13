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
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry as RpcEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind as RpcEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileKind as RpcFileKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonPrimitive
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
    val fileCases = listOf(
        WorkspaceFileReadResult("/actual/plain.txt", "text/plain", RpcFileKind.Text, 5, textContent = "hello", contentSha256 = helloSha256) to
            WorkspaceFilePayload("/actual/plain.txt", "text/plain", WorkspaceFileKind.Text, 5, textContent = "hello", contentSha256 = helloSha256),
        WorkspaceFileReadResult("/actual/README.md", "text/markdown", RpcFileKind.Markdown, 6, textContent = "# Docs") to
            WorkspaceFilePayload("/actual/README.md", "text/markdown", WorkspaceFileKind.Markdown, 6, textContent = "# Docs"),
        WorkspaceFileReadResult("/actual/index.html", "text/html", RpcFileKind.Html, 8, textContent = "<p>Hello") to
            WorkspaceFilePayload("/actual/index.html", "text/html", WorkspaceFileKind.Html, 8, textContent = "<p>Hello"),
        WorkspaceFileReadResult("/actual/logo.png", "image/png", RpcFileKind.Image, 3, dataBase64 = "AQID", imageWidth = 12, imageHeight = 7) to
            WorkspaceFilePayload("/actual/logo.png", "image/png", WorkspaceFileKind.Image, 3, dataBase64 = "AQID", imageWidth = 12, imageHeight = 7),
        WorkspaceFileReadResult("/actual/wide.png", "image/png", RpcFileKind.TooLarge, 32768, imageWidth = 8192, imageHeight = 1024,
            reason = "Image exceeds the 4096×4096 preview limit.") to
            WorkspaceFilePayload("/actual/wide.png", "image/png", WorkspaceFileKind.TooLarge, 32768, imageWidth = 8192, imageHeight = 1024,
                reason = "Image exceeds the 4096×4096 preview limit."),
        WorkspaceFileReadResult("/actual/archive.zip", "application/zip", RpcFileKind.UnsupportedBinary, 371,
            reason = "Binary files of this type cannot be previewed.") to
            WorkspaceFilePayload("/actual/archive.zip", "application/zip", WorkspaceFileKind.UnsupportedBinary, 371,
                reason = "Binary files of this type cannot be previewed."),
        WorkspaceFileReadResult("/actual/icon.svg", "image/svg+xml", RpcFileKind.Text, 6, textContent = "<svg/>") to
            WorkspaceFilePayload("/actual/icon.svg", "image/svg+xml", WorkspaceFileKind.Text, 6, textContent = "<svg/>"),
    ) + listOf(
        Triple("woff", "font/woff", "d09GRgAAAAAAAAAA"),
        Triple("woff2", "font/woff2", "d09GMgAAAAAAAAAA"),
        Triple("ttf", "font/ttf", "AAEAAAAAAAAAAAAA"),
        Triple("otf", "font/otf", "T1RUTwAAAAAAAAAA"),
    ).map { (extension, mimeType, base64) ->
        val path = "/actual/typeface.$extension"
        WorkspaceFileReadResult(path, mimeType, RpcFileKind.Text, 12, dataBase64 = base64) to
            WorkspaceFilePayload(path, mimeType, WorkspaceFileKind.Text, 12, dataBase64 = base64)
    }

    for ((wire, expected) in fileCases) {
        test("G108 maps ${expected.canonicalPath.substringAfterLast('/')} without reclassifying or losing content") {
            val fixture = WorkspaceHttpFixture { request ->
                request.assertPost("/api/workspace/files/read")
                assertEquals(
                    WorkspaceFileQuery("device-a", "alias", workingDirectory = "/selected", maxBytes = 8192),
                    BusinessJson.decode(WorkspaceFileQuery.serializer(), checkNotNull(request.body)),
                )
                WorkspaceReply(request, BusinessJson.encode(WorkspaceFileReadResult.serializer(), wire))
            }
            assertEquals(expected, fixture.port.readFile("device-a", "alias", workingDirectory = "/selected", maxBytes = 8192))
            assertEquals(1, fixture.requests.size)
        }
    }

    test("G108 uses the RPC preview budget when the port does not specify one") {
        val fixture = WorkspaceHttpFixture { request ->
            request.assertPost("/api/workspace/files/read")
            assertEquals(
                WorkspaceFileQuery("device-a", "/selected/empty.txt"),
                BusinessJson.decode(WorkspaceFileQuery.serializer(), checkNotNull(request.body)),
            )
            val wire = WorkspaceFileReadResult("/selected/empty.txt", "text/plain", RpcFileKind.Text, 0, textContent = "")
            WorkspaceReply(request, BusinessJson.encode(WorkspaceFileReadResult.serializer(), wire))
        }
        assertEquals(
            WorkspaceFilePayload("/selected/empty.txt", "text/plain", WorkspaceFileKind.Text, 0, textContent = ""),
            fixture.port.readFile("device-a", "/selected/empty.txt"),
        )
        assertEquals(1, fixture.requests.size)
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

    test("G108 preserves offline read failures and never switches environments") {
        val detail = "Workspace environment device-b is offline."
        val fixture = WorkspaceHttpFixture { request ->
            request.assertPost("/api/workspace/files/read")
            assertEquals(
                WorkspaceFileQuery("device-b", "/selected/index.html"),
                BusinessJson.decode(WorkspaceFileQuery.serializer(), checkNotNull(request.body)),
            )
            request.reject(BusinessErrorCode.UNAVAILABLE, detail)
        }
        val failure = assertFailsWith<BusinessCallException> {
            fixture.port.readFile("device-b", "/selected/index.html")
        }
        assertSame(fixture.failures.single(), failure)
        assertEquals("G108", failure.routeId)
        assertEquals(BusinessErrorCode.UNAVAILABLE, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
        assertContains(failure.message.orEmpty(), detail)
        assertEquals(2, fixture.requests.size) // Only the typed client's same-target read retry.
    }

    test("G108 forwards an authentication error to the existing failure observer before propagating it") {
        val fixture = WorkspaceHttpFixture { request ->
            request.assertPost("/api/workspace/files/read")
            request.reject(BusinessErrorCode.UNAUTHENTICATED, "Browser session expired.")
        }
        val failure = assertFailsWith<BusinessCallException> {
            fixture.port.readFile("device-b", "/selected/index.html")
        }
        assertSame(fixture.failures.single(), failure)
        assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
        assertEquals(1, fixture.requests.size)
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

private class WorkspaceHttpFixture(private val reply: (BusinessHttpRequest) -> BusinessHttpReply) : BusinessHttpTransport {
    val requests = mutableListOf<BusinessHttpRequest>()
    val failures = mutableListOf<BusinessCallException>()
    private val http = businessHttpClient("9.8.7", this).withFailureObserver { failures.add(it) }
    val port: WorkspaceFilesPort = BrowserWorkspaceFilesPort(httpGlobalBusiness(http, httpOAuthAttemptBusiness(http)))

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
