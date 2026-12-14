@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BusinessWireGoldenTest {
    @Test
    fun businessV015HeaderAndClassifiedRejections() {
        assertEquals("X-Kodex-Protocol", BusinessProtocolHeader)
        assertEquals(202, BusinessControlAcceptedStatus)
        assertEquals(409, BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT.status)
        assertEquals(409, BusinessErrorCode.SESSION_HAS_SCHEDULES.status)
        assertEquals(409, BusinessErrorCode.REVERT_CLOCK_MISMATCH.status)
        assertEquals(409, BusinessErrorCode.STREAM_NOT_CURRENT.status)
        assertEquals(410, BusinessErrorCode.STREAM_NOT_RETAINED.status)
        assertEquals(416, BusinessErrorCode.OFFSET_OUT_OF_RANGE.status)
        assertFalse(BusinessErrorCode.entries.any { it.name == "AGENT_NOT_ACTIVE" })
        assertFalse(BusinessErrorCode.entries.any { it.name == "AGENT_COMPLETED" })
    }

    @Test
    fun newSessionDefaultsCarryEnvironmentAndPolymorphicProviderConfig() {
        val serializer = KodexNewSessionSettings.serializer()
        val acp = KodexNewSessionSettings(
            defaultEnvironmentId = "env-remote",
            providerConfig = AgentProviderConfig.Acp("client-1", mapOf("model" to "fixture")),
            requestUserInputMode = RequestUserInputMode.NoQuestion,
        )
        val document = """{"defaultEnvironmentId":"env-remote","providerConfig":{"type":"acp","clientConfigId":"client-1","configOverrides":{"model":"fixture"}},"requestUserInputMode":"no_question"}"""
        assertEquals(acp, BusinessJson.decode(serializer, document))
        assertEquals(document, BusinessJson.encode(serializer, acp))
        assertEquals(
            KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("gpt-6.2-sol"))),
            BusinessJson.decode(serializer, "{}"),
        )
    }

    @Serializable
    private data class WireValue(
        val min: Long,
        val nonce: Long,
        val count: ULong,
        val limit: UInt = UInt.MAX_VALUE,
        val required: String?,
        val optional: String? = null,
        val bytes: ByteArray,
        val opaque: JsonObject,
    )

    @Test
    fun exactNumbersNullsBase64AndUnmodifiedOpaqueNumberTokens() {
        val serializer = WireValue.serializer()
        val document = """{"min":"-9223372036854775808","nonce":"9007199254740993","count":"18446744073709551615","required":null,"bytes":"AP8=","opaque":{"nonce":9007199254740993,"q":[-0,1e1000]}}"""
        val value = BusinessJson.decode(serializer, document)
        assertEquals(Long.MIN_VALUE, value.min)
        assertEquals(9_007_199_254_740_993L, value.nonce)
        assertEquals(ULong.MAX_VALUE, value.count)
        assertEquals(UInt.MAX_VALUE, value.limit)
        assertEquals(listOf<Byte>(0, -1), value.bytes.toList())
        assertNull(value.required)
        val encoded = BusinessJson.encode(serializer, value)
        assertEquals(
            """{"min":"-9223372036854775808","nonce":"9007199254740993","count":"18446744073709551615","limit":4294967295,"required":null,"optional":null,"bytes":"AP8=","opaque":{"nonce":9007199254740993,"q":[-0,1e1000]}}""",
            encoded,
        )
        assertEquals(readBusinessJson(encoded), BusinessJson.encodeToElement(serializer, value))
        assertEquals("\"9223372036854775807\"", BusinessJson.encode(Long.serializer(), Long.MAX_VALUE))
        assertEquals("9223372036854775807", Json.encodeToString(Long.serializer(), Long.MAX_VALUE))
        for (malformed in listOf(
            document.replace(""""9007199254740993"""", "9007199254740993"),
            document.replace("18446744073709551615", "18446744073709551616"),
            document.replace("-9223372036854775808", "-0"),
            document.replace(""""required":null,""", ""),
            document.replace(""""required":null""", """"extra":true,"required":null"""),
            document.replace("AP8=", "AP8"),
            document.replace("AP8=", "AP9="),
            document.replace(""""nonce":9007199254740993""", """"nonce":0,"non\u0063e":1"""),
        )) assertFailsWith<SerializationException>(malformed) { BusinessJson.decode(serializer, malformed) }
    }

    @Test
    fun utf8OffsetAndCompleteSseFrame() {
        val text = "a中🙂\r\n"
        val utf8 = text.encodeToByteArray()
        assertEquals(10u, BusinessUtf8.byteCount(text))
        assertEquals(listOf(0, 1, 4, 8, 9, 10), (0..11).filter { BusinessUtf8.isBoundary(utf8, it.toUInt()) })
        assertEquals(10u, BusinessUtf8.advance(4u, "🙂\r\n"))
        assertFailsWith<IllegalArgumentException> { BusinessUtf8.advance(UInt.MAX_VALUE, "a") }
        assertFailsWith<IllegalArgumentException> { BusinessUtf8.byteCount("\uD800") }
        val ser = String.serializer()
        val frame = "event: text\ndata: \"a中🙂\\r\\n\"\n\n"
        assertEquals(frame, BusinessSse.frame(BusinessSseEvent.Text, ser, text))
        assertEquals(BusinessSseFrame.Value(text), BusinessSse.decodeFrame(frame.encodeToByteArray(), BusinessSseEvent.Text, ser))
        assertNull(BusinessSse.decodeFrame(BusinessSseKeepalive.encodeToByteArray(), BusinessSseEvent.Text, ser))
        assertFailsWith<SerializationException> {
            BusinessSse.decodeFrame(frame.dropLast(1).encodeToByteArray(), BusinessSseEvent.Text, ser)
        }
        val error = BusinessError(BusinessErrorCode.OUTPUT_NOT_RETAINED, "req-1")
        val terminal = BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error)
        assertEquals(
            "event: error\ndata: {\"code\":\"OUTPUT_NOT_RETAINED\",\"requestId\":\"req-1\",\"effect\":null,\"details\":null}\n\n",
            terminal,
        )
        assertEquals(BusinessSseFrame.Error(error), BusinessSse.decodeFrame(terminal.encodeToByteArray(), BusinessSseEvent.Text, ser))
        assertFailsWith<SerializationException> { BusinessJson.decode(ser, "\"\\uD800\"") }
        assertFailsWith<SerializationException> { BusinessJson.encode(ser, "\uDC00") }
        assertFailsWith<SerializationException> { BusinessJson.decode(ser, byteArrayOf(34, -64, -128, 34)) }
    }

    @Test
    fun referenceAndScalarGrammar() {
        assertTrue(isBusinessOpaqueReference("AAAAAAAAAAAAAAAAAAAAAA"))
        assertTrue(isBusinessOpaqueReference("_".repeat(21) + "w"))
        for (s in listOf("A".repeat(21), "A".repeat(22) + "=", "A".repeat(21) + "B", "A".repeat(20) + "/A")) {
            assertFalse(isBusinessOpaqueReference(s))
        }
        for (s in listOf("+0", "-0", "00", "-01", "１", "1e1", " 1", "١", "9223372036854775808")) {
            assertNull(BusinessDecimal.longOrNull(s), s)
        }
    }

    @Test
    fun deepOpaqueArraysKeepTheirNumbersWithoutUsingTheCallStack() {
        val depth = 5000
        val expectedLeaf = "123456789012345678901234567890e2000"
        val wire = "[".repeat(depth) + expectedLeaf + "]".repeat(depth)
        val serializer = JsonElement.serializer()
        val encoded = BusinessJson.encode(serializer, BusinessJson.decode(serializer, wire))
        assertEquals(wire, encoded)
        // Avoid kotlinx.serialization JsonArray.equals recursion on 5000-deep trees (overflows smaller JVM stacks).
        var left: JsonElement = readBusinessJson(wire)
        var right: JsonElement = readBusinessJson(encoded)
        repeat(depth) {
            val leftArray = left as JsonArray
            val rightArray = right as JsonArray
            assertEquals(1, leftArray.size)
            assertEquals(1, rightArray.size)
            left = leftArray[0]
            right = rightArray[0]
        }
        val leftLeaf = left as JsonPrimitive
        val rightLeaf = right as JsonPrimitive
        assertFalse(leftLeaf.isString)
        assertFalse(rightLeaf.isString)
        assertEquals(expectedLeaf, leftLeaf.content)
        assertEquals(leftLeaf, rightLeaf)
    }

    @Test
    fun writeSideGuardsRejectInvalidUnicodeAndOpaqueLiteralsAndEscapeControlChars() {
        val stringSer = String.serializer()
        val mapSer = MapSerializer(stringSer, stringSer)
        val elementSer = JsonElement.serializer()

        // Unpaired surrogates rejected directly on encode and encodeToElement without production re-read.
        for (bad in listOf("\uD800", "\uDC00", "\uD800a", "a\uD800", "a\uDC00", "\uDC00\uD800")) {
            assertFailsWith<BusinessWireException>(bad) { BusinessJson.encode(stringSer, bad) }
            assertFailsWith<BusinessWireException>(bad) { BusinessJson.encodeToElement(stringSer, bad) }
            assertFailsWith<BusinessWireException>(bad) { BusinessJson.encode(mapSer, mapOf(bad to "ok")) }
            assertFailsWith<BusinessWireException>(bad) { BusinessJson.encode(elementSer, JsonObject(mapOf(bad to JsonPrimitive("ok")))) }
            assertFailsWith<BusinessWireException>(bad) { BusinessJson.encode(elementSer, JsonObject(mapOf("k" to JsonPrimitive(bad)))) }
        }

        // Valid surrogate pairs and all ASCII control characters 0x00..0x1F escape cleanly and pass strict reader.
        val allControls = buildString {
            for (code in 0..0x1F) append(code.toChar())
            append("🙂\"\\")
        }
        val encodedControls = BusinessJson.encode(stringSer, allControls)
        assertEquals(JsonPrimitive(allControls), readBusinessJson(encodedControls))
        assertEquals(allControls, BusinessJson.decode(stringSer, encodedControls))

        // Invalid unquoted literals inside opaque JsonElement rejected directly on write.
        for (badLiteral in listOf("NaN", "Infinity", "-Infinity", "+1", "01", "-01", "1.", ".5", "1e", "not_json", "")) {
            val badElement = JsonObject(mapOf("v" to JsonUnquotedLiteral(badLiteral)))
            assertFailsWith<BusinessWireException>(badLiteral) { BusinessJson.encode(elementSer, badElement) }
            assertFailsWith<BusinessWireException>(badLiteral) { BusinessJson.encodeToElement(elementSer, badElement) }
        }
    }
}
