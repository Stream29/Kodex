package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.MaxTerminalReportDecodedBytes
import io.github.stream29.kodex.env.protocol.MaxTerminalReportWireBodyBytes
import io.github.stream29.kodex.env.protocol.TerminalReportConflictResponse
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.env.protocol.TerminalReportRequest
import io.github.stream29.kodex.env.protocol.TerminalReportResponse
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlock
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

private class RecordedTerminalReport(
    val ref: EnvironmentTerminalRef,
    val envId: EnvironmentId,
    val offset: ULong,
    val bytes: ByteArray,
    val exitCode: Int?,
)

private val ValidTerminalRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
private val BoundEnvId = EnvironmentId("env-report-routes-test")
private const val ValidAgentToken = "valid-agent-token"
private const val UnboundAgentToken = "unbound-agent-token"

private fun withTerminalReportApp(
    sinkResult: (RecordedTerminalReport) -> TerminalHttpReportResult = { rec ->
        TerminalHttpReportResult.Accepted(
            acceptedOffset = rec.offset + rec.bytes.size.toULong(),
            leaseSeconds = 60L,
        )
    },
    block: suspend ApplicationTestBuilder.(MutableList<RecordedTerminalReport>) -> Unit,
) {
    val recorded = mutableListOf<RecordedTerminalReport>()
    testApplication {
        application {
            installCloudJsonAndStatusPages()
            install(Authentication) {
                bearer(AgentBearerAuth) {
                    authenticate { cred ->
                        when (cred.token) {
                            ValidAgentToken -> AgentPrincipal(
                                AuthenticatedTokenContext("tok-1", TokenRole.EnvironmentAgent, BoundEnvId),
                            )
                            UnboundAgentToken -> AgentPrincipal(
                                AuthenticatedTokenContext("tok-2", TokenRole.EnvironmentAgent, null),
                            )
                            else -> null
                        }
                    }
                }
            }
            routing {
                installCloudAgentTerminalReportRoutes(
                    TerminalReportSink { ref, callerEnvId, offset, deltaBytes, exitCode ->
                        val entry = RecordedTerminalReport(ref, callerEnvId, offset, deltaBytes.copyOf(), exitCode)
                        recorded += entry
                        sinkResult(entry)
                    },
                )
            }
        }
        block(recorded)
    }
}

val cloudAgentTerminalReportRoutesTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("accepts binary octet-stream identity, gzip, empty heartbeat, zero-byte and negative exit, exact 128 KiB, and transitional JSON dual-read") {
        withTerminalReportApp { recorded ->
            val path = "$AgentTerminalReportPathPrefix/${ValidTerminalRef.value}/report"

            // 1. Raw identity octet-stream (case-insensitive media type, OWS-trimmed headers, explicit identity encoding)
            val rawPayload = "hello terminal 世界\n".encodeToByteArray()
            val rawResp = client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                header(HttpHeaders.ContentEncoding, " IDENTITY ")
                header(TerminalReportOffsetHeader.lowercase(), " 0\t")
                setBody(ByteArrayContent(rawPayload, ContentType("APPLICATION", "OCTET-STREAM")))
            }
            assertEquals(HttpStatusCode.OK, rawResp.status)
            val rawAck = EnvironmentControlJson.decodeFromString(TerminalReportResponse.serializer(), rawResp.bodyAsText())
            assertEquals(rawPayload.size.toULong(), rawAck.acceptedOffset)
            assertEquals(1, recorded.size)
            assertEquals(0uL, recorded[0].offset)
            assertContentEquals(rawPayload, recorded[0].bytes)
            assertEquals(null, recorded[0].exitCode)

            // 2. Empty heartbeat (0 B raw, no Content-Encoding, no exit code)
            val hbResp = client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                header(TerminalReportOffsetHeader, rawPayload.size.toString())
                setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
            }
            assertEquals(HttpStatusCode.OK, hbResp.status)
            assertEquals(2, recorded.size)
            assertEquals(0, recorded[1].bytes.size)
            assertEquals(null, recorded[1].exitCode)

            // 3. Gzip octet-stream at exact 128 KiB decoded limit (with OS=0x03 variant)
            val exactMaxRaw = ByteArray(MaxTerminalReportDecodedBytes) { ((it % 64) + 32).toByte() }
            val exactMaxGzip = compressBlock(exactMaxRaw, ZlibFormat.Gzip).also { it[9] = 0x03 }
            val gzResp = client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                header(HttpHeaders.ContentEncoding, "gzip")
                header(TerminalReportOffsetHeader, rawPayload.size.toString())
                setBody(ByteArrayContent(exactMaxGzip, ContentType.Application.OctetStream))
            }
            assertEquals(HttpStatusCode.OK, gzResp.status)
            assertEquals(3, recorded.size)
            assertContentEquals(exactMaxRaw, recorded[2].bytes)

            // 4. Zero-byte exit with exitCode=0 and negative exitCode=-15
            val exitZero = client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                header(TerminalReportOffsetHeader, "100")
                header(TerminalReportExitCodeHeader, "0")
                setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
            }
            assertEquals(HttpStatusCode.OK, exitZero.status)
            assertEquals(0, recorded[3].exitCode)

            val exitNeg = client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                header(TerminalReportOffsetHeader, "100")
                header(TerminalReportExitCodeHeader, "-15")
                setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
            }
            assertEquals(HttpStatusCode.OK, exitNeg.status)
            assertEquals(-15, recorded[4].exitCode)

            // 5. Transitional legacy JSON with charset=UTF-8 + identity encoding + exact 128 KiB Base64
            val jsonPayload = Base64.getEncoder().encodeToString(exactMaxRaw)
            val jsonBody = EnvironmentControlJson.encodeToString(
                TerminalReportRequest.serializer(),
                TerminalReportRequest(offset = 200uL, dataBase64 = jsonPayload, exitCode = 7),
            )
            val jsonResp = client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                header(HttpHeaders.ContentEncoding, "identity")
                setBody(ByteArrayContent(jsonBody.encodeToByteArray(), ContentType.Application.Json.withParameter("charset", "UTF-8")))
            }
            assertEquals(HttpStatusCode.OK, jsonResp.status)
            assertEquals(6, recorded.size)
            assertEquals(200uL, recorded[5].offset)
            assertContentEquals(exactMaxRaw, recorded[5].bytes)
            assertEquals(7, recorded[5].exitCode)
        }
    }

    test("rejects unsupported/missing/duplicate Content-Type and Content-Encoding with 415 without touching store") {
        withTerminalReportApp { recorded ->
            val path = "$AgentTerminalReportPathPrefix/${ValidTerminalRef.value}/report"

            // Missing Content-Type
            assertEquals(
                HttpStatusCode.UnsupportedMediaType,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(TerminalReportOffsetHeader, "0")
                }.status,
            )

            // Unsupported Content-Type (text/plain)
            assertEquals(
                HttpStatusCode.UnsupportedMediaType,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(TerminalReportOffsetHeader, "0")
                    setBody(ByteArrayContent("hi".encodeToByteArray(), ContentType.Text.Plain))
                }.status,
            )

            // Duplicate Content-Type headers (comma-joined over HTTP & multi-header parser check)
            assertEquals(null, parseReportContentType(listOf("application/octet-stream", "application/json")))
            assertEquals(
                HttpStatusCode.UnsupportedMediaType,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(HttpHeaders.ContentType, "application/octet-stream, application/json")
                    header(TerminalReportOffsetHeader, "0")
                }.status,
            )

            // Legacy JSON + gzip -> 415
            val jsonGz = compressBlock("""{"offset":0}""".encodeToByteArray(), ZlibFormat.Gzip)
            assertEquals(
                HttpStatusCode.UnsupportedMediaType,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(HttpHeaders.ContentEncoding, "gzip")
                    setBody(ByteArrayContent(jsonGz, ContentType.Application.Json))
                }.status,
            )

            // Stacked, duplicate, empty, or unsupported Content-Encoding -> 415
            for (badEnc in listOf("deflate", "br", "x-gzip", "gzip, gzip", "identity, gzip", " ")) {
                assertEquals(
                    HttpStatusCode.UnsupportedMediaType,
                    client.post(path) {
                        header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                        header(HttpHeaders.ContentEncoding, badEnc)
                        header(TerminalReportOffsetHeader, "0")
                        setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                    }.status,
                    "Expected 415 for Content-Encoding '$badEnc'",
                )
            }

            // Duplicate Content-Encoding header lines -> 415
            assertEquals(
                HttpStatusCode.UnsupportedMediaType,
                client.post(path) {
                    headers {
                        append(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                        append(HttpHeaders.ContentEncoding, "gzip")
                        append(HttpHeaders.ContentEncoding, "gzip")
                        append(TerminalReportOffsetHeader, "0")
                    }
                    setBody(ByteArrayContent(compressBlock("abc".encodeToByteArray(), ZlibFormat.Gzip), ContentType.Application.OctetStream))
                }.status,
            )

            // Non-UTF-8 JSON charset -> 415
            assertEquals(
                HttpStatusCode.UnsupportedMediaType,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    setBody(ByteArrayContent("""{"offset":0}""".encodeToByteArray(), ContentType.Application.Json.withParameter("charset", "ISO-8859-1")))
                }.status,
            )

            assertEquals(0, recorded.size)
        }
    }

    test("rejects malformed headers, mixed metadata, corrupt gzip, and invalid JSON/Base64 with 400 without touching store") {
        withTerminalReportApp { recorded ->
            val path = "$AgentTerminalReportPathPrefix/${ValidTerminalRef.value}/report"

            // Missing offset
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                }.status,
            )

            // Invalid offsets (empty, negative, plus, comma list, hex, overflow)
            for (badOffset in listOf("", " ", "-1", "+1", "1,2", "0x10", "18446744073709551616", "12a")) {
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post(path) {
                        header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                        header(TerminalReportOffsetHeader, badOffset)
                        setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                    }.status,
                    "Expected 400 for offset '$badOffset'",
                )
            }

            // Duplicate offset header
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post(path) {
                    headers {
                        append(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                        append(TerminalReportOffsetHeader, "0")
                        append(TerminalReportOffsetHeader, "0")
                    }
                    setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                }.status,
            )

            // Invalid exit codes (empty value, plus sign, comma list, overflow, non-digit)
            for (badExit in listOf("", " ", "+0", "-", "0,1", "2147483648", "-2147483649", "abc")) {
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post(path) {
                        header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                        header(TerminalReportOffsetHeader, "0")
                        header(TerminalReportExitCodeHeader, badExit)
                        setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                    }.status,
                    "Expected 400 for exitCode '$badExit'",
                )
            }

            // Mixed metadata headers on legacy JSON -> 400
            val validJson = """{"offset":0,"dataBase64":""}""".encodeToByteArray()
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(TerminalReportOffsetHeader, "0")
                    setBody(ByteArrayContent(validJson, ContentType.Application.Json))
                }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(TerminalReportExitCodeHeader, "0")
                    setBody(ByteArrayContent(validJson, ContentType.Application.Json))
                }.status,
            )

            // Corrupt gzip payloads: empty, bad CRC32, bad ISIZE, truncated, concatenated, trailing byte, zlib instead of gzip
            val validGzip = compressBlock("payload-line\n".encodeToByteArray(), ZlibFormat.Gzip)
            val badGzipPayloads = listOf(
                ByteArray(0),
                validGzip.copyOf().also { it[it.size - 6] = (it[it.size - 6].toInt() xor 0xFF).toByte() },
                validGzip.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() },
                validGzip.copyOf(validGzip.size - 2),
                validGzip + validGzip,
                validGzip + byteArrayOf(0x00),
                compressBlock("payload-line\n".encodeToByteArray(), ZlibFormat.Zlib),
            )
            for (badGzip in badGzipPayloads) {
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post(path) {
                        header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                        header(HttpHeaders.ContentEncoding, "gzip")
                        header(TerminalReportOffsetHeader, "0")
                        setBody(ByteArrayContent(badGzip, ContentType.Application.OctetStream))
                    }.status,
                )
            }

            // Invalid JSON, invalid UTF-8 JSON, invalid Base64
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    setBody(ByteArrayContent("{not-json".encodeToByteArray(), ContentType.Application.Json))
                }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    setBody(ByteArrayContent(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), ContentType.Application.Json))
                }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    setBody(ByteArrayContent("""{"offset":0,"dataBase64":"!!!bad-b64!!!"}""".encodeToByteArray(), ContentType.Application.Json))
                }.status,
            )

            assertEquals(0, recorded.size)
        }
    }

    test("enforces 256 KiB wire and 128 KiB decoded limits for identity, gzip zip-bomb, chunked stream, and legacy JSON Base64 with 413") {
        withTerminalReportApp { recorded ->
            val path = "$AgentTerminalReportPathPrefix/${ValidTerminalRef.value}/report"

            // 1. Identity octet-stream 128 KiB + 1 -> 413
            assertEquals(
                HttpStatusCode.PayloadTooLarge,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(TerminalReportOffsetHeader, "0")
                    setBody(ByteArrayContent(ByteArray(MaxTerminalReportDecodedBytes + 1) { 0x41 }, ContentType.Application.OctetStream))
                }.status,
            )

            // 2. Chunked (no Content-Length) identity octet-stream 128 KiB + 1 -> 413
            val chunkedBody = object : OutgoingContent.WriteChannelContent() {
                override val contentType: ContentType = ContentType.Application.OctetStream
                override val contentLength: Long? = null
                override suspend fun writeTo(channel: ByteWriteChannel) {
                    val block = ByteArray(16 * 1024) { 0x42 }
                    repeat(8) { channel.writeFully(block) }
                    channel.writeFully(byteArrayOf(0x43))
                }
            }
            assertEquals(
                HttpStatusCode.PayloadTooLarge,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(TerminalReportOffsetHeader, "0")
                    setBody(chunkedBody)
                }.status,
            )

            // 3. Gzip 128 KiB + 1 and 1 MiB zip-bomb -> 413
            for (plainSize in listOf(MaxTerminalReportDecodedBytes + 1, 1024 * 1024)) {
                val bomb = compressBlock(ByteArray(plainSize) { 0x41 }, ZlibFormat.Gzip)
                assertEquals(
                    HttpStatusCode.PayloadTooLarge,
                    client.post(path) {
                        header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                        header(HttpHeaders.ContentEncoding, "gzip")
                        header(TerminalReportOffsetHeader, "0")
                        setBody(ByteArrayContent(bomb, ContentType.Application.OctetStream))
                    }.status,
                )
            }

            // 4. Wire body exceeding 256 KiB -> 413
            assertEquals(
                HttpStatusCode.PayloadTooLarge,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(HttpHeaders.ContentEncoding, "gzip")
                    header(TerminalReportOffsetHeader, "0")
                    setBody(ByteArrayContent(ByteArray(MaxTerminalReportWireBodyBytes + 1), ContentType.Application.OctetStream))
                }.status,
            )

            // 5. Legacy JSON Base64 decoding to 128 KiB + 1 -> 413
            val overB64 = Base64.getEncoder().encodeToString(ByteArray(MaxTerminalReportDecodedBytes + 1) { 0x44 })
            val overJson = EnvironmentControlJson.encodeToString(
                TerminalReportRequest.serializer(),
                TerminalReportRequest(offset = 0uL, dataBase64 = overB64),
            )
            assertEquals(
                HttpStatusCode.PayloadTooLarge,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    setBody(ByteArrayContent(overJson.encodeToByteArray(), ContentType.Application.Json))
                }.status,
            )

            assertEquals(0, recorded.size)
        }
    }

    test("preserves 401, 403, 409 conflict, and 410 gone responses on binary reports") {
        val path = "$AgentTerminalReportPathPrefix/${ValidTerminalRef.value}/report"
        withTerminalReportApp(sinkResult = { TerminalHttpReportResult.Conflict(expectedOffset = 42uL) }) { _ ->
            // Missing token -> 401
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.post(path) {
                    header(TerminalReportOffsetHeader, "0")
                    setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                }.status,
            )
            // Unbound agent token -> 403
            assertEquals(
                HttpStatusCode.Forbidden,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $UnboundAgentToken")
                    header(TerminalReportOffsetHeader, "0")
                    setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                }.status,
            )
            // Conflict -> 409 with expectedOffset
            val conflict = client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                header(TerminalReportOffsetHeader, "99")
                setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
            }
            assertEquals(HttpStatusCode.Conflict, conflict.status)
            val parsed = EnvironmentControlJson.decodeFromString(TerminalReportConflictResponse.serializer(), conflict.bodyAsText())
            assertEquals(42uL, parsed.expectedOffset)
        }

        withTerminalReportApp(sinkResult = { TerminalHttpReportResult.Gone }) { _ ->
            assertEquals(
                HttpStatusCode.Gone,
                client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $ValidAgentToken")
                    header(TerminalReportOffsetHeader, "0")
                    setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                }.status,
            )
        }
    }
}
