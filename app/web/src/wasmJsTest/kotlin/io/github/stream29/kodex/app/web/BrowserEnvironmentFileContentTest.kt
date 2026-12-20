@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.EnvironmentFileConflictReason
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFileRead
import io.github.stream29.kodex.app.application.contract.EnvironmentFileUnavailableException
import io.github.stream29.kodex.app.application.contract.FileReadCondition
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.io.encoding.Base64
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@JsFun("(request) => request.url")
private external fun testRequestUrl(request: JsAny): String

@JsFun("""(base64, status, pathHeader, sizeHeader, versionHeader, contentType, contentLength) => {
    const headers = new Headers();
    if (pathHeader !== null) headers.set('X-Kodex-File-Path', pathHeader);
    if (sizeHeader !== null) headers.set('X-Kodex-File-Size', sizeHeader);
    if (versionHeader !== null) headers.set('X-Kodex-File-Version', versionHeader);
    if (contentType !== null) headers.set('Content-Type', contentType);
    if (contentLength !== null) headers.set('Content-Length', contentLength);
    if (status === 204) {
        return Promise.resolve(new Response(null, { status: 204, headers }));
    }
    const bin = atob(base64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return Promise.resolve(new Response(bytes, { status, headers }));
}""")
private external fun mockBinaryResponse(
    base64: String,
    status: Int,
    pathHeader: String?,
    sizeHeader: String?,
    versionHeader: String?,
    contentType: String?,
    contentLength: String?,
): Promise<JsAny>

@JsFun("""(jsonBody, status, pathHeader, sizeHeader) => {
    const headers = new Headers({ 'Content-Type': 'application/json' });
    if (pathHeader !== null) headers.set('X-Kodex-File-Path', pathHeader);
    if (sizeHeader !== null) headers.set('X-Kodex-File-Size', sizeHeader);
    return Promise.resolve(new Response(jsonBody, { status, headers }));
}""")
private external fun mockJsonResponse(
    jsonBody: String,
    status: Int,
    pathHeader: String?,
    sizeHeader: String?,
): Promise<JsAny>

@JsFun("(message) => Promise.reject(new TypeError(message))")
private external fun mockNetworkFailure(message: String): Promise<JsAny>

private val ValidSha256A = "a".repeat(64)
private val ValidSha256B = "b".repeat(64)
private const val ValidPngBase64 =
    "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg=="

val browserEnvironmentFileContentTest by testSuite {
    test("maps FileReadCondition to ifVersion without workingDirectory and computes contentSha256 for Text and Markdown") {
        withContext(Dispatchers.Default) {
            val urls = mutableListOf<String>()
            val observed = mutableListOf<BusinessCallException>()
            val markdownBytes = "# Hello\nBody\n".encodeToByteArray()
            val expectedSha = SHA256().digest(markdownBytes).toHexString()
            var responseFactory: (String) -> Promise<JsAny> = {
                mockBinaryResponse(
                    base64 = Base64.encode(markdownBytes),
                    status = 200,
                    pathHeader = "%2Frepo%2FREADME.md",
                    sizeHeader = markdownBytes.size.toString(),
                    versionHeader = null,
                    contentType = "application/octet-stream",
                    contentLength = null,
                )
            }
            val content = BrowserEnvironmentFileContent("1.0.0", observer = { observed += it }) { req ->
                val url = testRequestUrl(req)
                urls += url
                responseFactory(url)
            }

            // Once: no ifVersion query parameter, computes contentSha256, version is null.
            val onceResult = assertIs<EnvironmentFileRead.Content>(
                content.read(EnvironmentFileLocation("env-1", "/repo/README.md"), condition = FileReadCondition.Once),
            )
            assertEquals(EnvironmentFileKind.Markdown, onceResult.payload.kind)
            assertEquals(expectedSha, onceResult.payload.contentSha256)
            assertNull(onceResult.version)
            assertFalse("ifVersion=" in urls.last(), urls.last())
            assertFalse("workingDirectory=" in urls.last(), urls.last())

            // Observe with text file and missing version header: still computes contentSha256, returns version = null.
            val textBytes = "plain text".encodeToByteArray()
            val expectedTextSha = SHA256().digest(textBytes).toHexString()
            responseFactory = {
                mockBinaryResponse(
                    base64 = Base64.encode(textBytes),
                    status = 200,
                    pathHeader = "%2Frepo%2Fnotes.txt",
                    sizeHeader = textBytes.size.toString(),
                    versionHeader = null,
                    contentType = "application/octet-stream",
                    contentLength = null,
                )
            }
            val observeNoVersion = assertIs<EnvironmentFileRead.Content>(
                content.read(EnvironmentFileLocation("env-1", "/repo/notes.txt"), condition = FileReadCondition.Observe),
            )
            assertEquals(EnvironmentFileKind.Text, observeNoVersion.payload.kind)
            assertEquals(expectedTextSha, observeNoVersion.payload.contentSha256)
            assertNull(observeNoVersion.version)
            assertTrue(urls.last().endsWith("&ifVersion="), urls.last())

            // Observe with valid 64-hex version header returns that version.
            val pngBytes = Base64.decode(ValidPngBase64)
            responseFactory = {
                mockBinaryResponse(
                    base64 = ValidPngBase64,
                    status = 200,
                    pathHeader = "%2Ftmp%2Fchart.png",
                    sizeHeader = pngBytes.size.toString(),
                    versionHeader = ValidSha256A,
                    contentType = "application/octet-stream",
                    contentLength = null,
                )
            }
            val observeImage = assertIs<EnvironmentFileRead.Content>(
                content.read(EnvironmentFileLocation("env-1", "/tmp/chart.png"), condition = FileReadCondition.Observe),
            )
            assertEquals(EnvironmentFileKind.Image, observeImage.payload.kind)
            assertEquals(ValidSha256A, observeImage.version)

            // Matching 204 on IfChanged returns Unchanged.
            responseFactory = {
                mockBinaryResponse(
                    base64 = "",
                    status = 204,
                    pathHeader = "%2Ftmp%2Fchart.png",
                    sizeHeader = pngBytes.size.toString(),
                    versionHeader = ValidSha256A,
                    contentType = null,
                    contentLength = null,
                )
            }
            val unchanged = content.read(
                EnvironmentFileLocation("env-1", "/tmp/chart.png"),
                condition = FileReadCondition.IfChanged(ValidSha256A),
            )
            assertEquals(EnvironmentFileRead.Unchanged, unchanged)
            assertTrue("&ifVersion=$ValidSha256A" in urls.last(), urls.last())
            assertTrue(observed.isEmpty())
        }
    }

    test("protocol violations (invalid 204, invalid version header, invalid 200 headers) are never wrapped as BusinessCallFailure.Transient") {
        withContext(Dispatchers.Default) {
            val observed = mutableListOf<BusinessCallException>()
            val pngBytes = Base64.decode(ValidPngBase64)
            val cases: List<Pair<FileReadCondition, () -> Promise<JsAny>>> = listOf(
                // 204 returned for Once
                FileReadCondition.Once to {
                    mockBinaryResponse("", 204, "%2Ftmp%2Fa.png", "10", ValidSha256A, null, null)
                },
                // 204 returned for Observe
                FileReadCondition.Observe to {
                    mockBinaryResponse("", 204, "%2Ftmp%2Fa.png", "10", ValidSha256A, null, null)
                },
                // 204 returned with mismatched version
                FileReadCondition.IfChanged(ValidSha256A) to {
                    mockBinaryResponse("", 204, "%2Ftmp%2Fa.png", "10", ValidSha256B, null, null)
                },
                // 204 missing path header
                FileReadCondition.IfChanged(ValidSha256A) to {
                    mockBinaryResponse("", 204, null, "10", ValidSha256A, null, null)
                },
                // 200 with non-64-lowercase-hex version header (short / uppercase)
                FileReadCondition.Observe to {
                    mockBinaryResponse(ValidPngBase64, 200, "%2Ftmp%2Fa.png", pngBytes.size.toString(), "not-a-sha256", "application/octet-stream", null)
                },
                FileReadCondition.Observe to {
                    mockBinaryResponse(ValidPngBase64, 200, "%2Ftmp%2Fa.png", pngBytes.size.toString(), "A".repeat(64), "application/octet-stream", null)
                },
                // 200 carrying forbidden Content-Length header
                FileReadCondition.Once to {
                    mockBinaryResponse(ValidPngBase64, 200, "%2Ftmp%2Fa.png", pngBytes.size.toString(), null, "application/octet-stream", pngBytes.size.toString())
                },
                // 200 with wrong Content-Type
                FileReadCondition.Once to {
                    mockBinaryResponse(ValidPngBase64, 200, "%2Ftmp%2Fa.png", pngBytes.size.toString(), null, "image/png", null)
                },
                // 200 with malformed percent-encoding in path header
                FileReadCondition.Once to {
                    mockBinaryResponse(ValidPngBase64, 200, "%E0%A4%A", pngBytes.size.toString(), null, "application/octet-stream", null)
                },
                // IfChanged with non-sha256 version passed by caller
                FileReadCondition.IfChanged("invalid-version") to {
                    error("Fetch must not be called for invalid client IfChanged version")
                },
            )

            for ((condition, responseFactory) in cases) {
                val content = BrowserEnvironmentFileContent("1.0.0", observer = { observed += it }) {
                    responseFactory()
                }
                assertFailsWith<EnvironmentFileProtocolException>("Expected protocol exception for $condition") {
                    content.read(EnvironmentFileLocation("env-1", "/tmp/a.png"), condition = condition)
                }
            }
            assertTrue(observed.isEmpty(), "Protocol violations must not notify outage observer: $observed")
        }
    }

    test("413 maps to TooLarge, 404 throws EnvironmentFileUnavailableException, and network failures remain BusinessCallFailure.Transient") {
        withContext(Dispatchers.Default) {
            val observed = mutableListOf<BusinessCallException>()

            // 413 TooLarge
            val tooLargeContent = BrowserEnvironmentFileContent("1.0.0", observer = { observed += it }) {
                mockJsonResponse(
                    BusinessJson.encode(BusinessError.serializer(), BusinessError(BusinessErrorCode.REQUEST_TOO_LARGE, "r1", BusinessEffect.NotApplied)),
                    status = 413,
                    pathHeader = "%2Ftmp%2Fbig.png",
                    sizeHeader = (EnvironmentPreviewMaxBytes + 1).toString(),
                )
            }
            val tooLarge = assertIs<EnvironmentFileRead.Content>(
                tooLargeContent.read(EnvironmentFileLocation("env-1", "/tmp/big.png")),
            )
            assertEquals(EnvironmentFileKind.TooLarge, tooLarge.payload.kind)
            assertNull(tooLarge.version)
            assertTrue(observed.isEmpty())

            // 404 NotFound
            val notFoundContent = BrowserEnvironmentFileContent("1.0.0", observer = { observed += it }) {
                mockJsonResponse(
                    BusinessJson.encode(BusinessError.serializer(), BusinessError(BusinessErrorCode.NOT_FOUND, "r2", BusinessEffect.NotApplied)),
                    status = 404,
                    pathHeader = null,
                    sizeHeader = null,
                )
            }
            val unavailable = assertFailsWith<EnvironmentFileUnavailableException> {
                notFoundContent.read(EnvironmentFileLocation("env-1", "/tmp/missing.png"))
            }
            assertEquals(EnvironmentFileConflictReason.NotFound, unavailable.reason)
            assertTrue(observed.isEmpty())

            // Real network outage wraps as BusinessCallFailure.Transient and notifies observer.
            val outageContent = BrowserEnvironmentFileContent("1.0.0", observer = { observed += it }) {
                mockNetworkFailure("Failed to fetch")
            }
            val callFailure = assertFailsWith<BusinessCallException> {
                outageContent.read(EnvironmentFileLocation("env-1", "/tmp/a.png"))
            }
            assertEquals(BusinessCallFailure.Transient, callFailure.failure)
            assertEquals(1, observed.size)
            assertEquals(BusinessCallFailure.Transient, observed.single().failure)
        }
    }
}
