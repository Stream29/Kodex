package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.backend.http.BusinessJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class FrontendHttpModelGoldenTest {
    @Test
    fun explicitAcpStopRoundTripsThroughAwaitEvents() {
        val serializer = AwaitTriggeredEvent.serializer()
        val stopped = AwaitTriggeredEvent.AcpSessionStopped(12, AcpSessionStateValue.Stopped, null, "user_stop", 31)
        val wire = """{"type":"acp_session_stopped","acp_session_id":12,"state":{"type":"stopped"},"turn_id":null,"stop_reason":"user_stop","latest_seq":31}"""
        assertEquals(wire, BusinessJson.encode(serializer, stopped))
        assertEquals(stopped, BusinessJson.decode(serializer, wire))
    }

    @Test
    fun currentStateUsesOrderedIndependentSlotsAndOpaqueLongs() {
        val ser = AgentStateSnapshot.serializer()
        val snapshot = AgentStateSnapshot.ActiveOutput.Message(
            Long.MIN_VALUE,
            OutputPresentation.Message(null),
            listOf(
                OutputPart.Text(OutputSlot.MessageContent(9_007_199_254_740_993L), TextKey("AAAAAAAAAAAAAAAAAAAAAA")),
                OutputPart.ImagePlaceholder(OutputSlot.MessageContent(0L)),
            ),
        )
        val golden = """{"type":"request_message","nonce":"-9223372036854775808","presentation":{"role":null},"parts":[{"type":"text","slot":{"type":"message_content","contentIndex":"9007199254740993"},"textKey":"AAAAAAAAAAAAAAAAAAAAAA"},{"type":"image_placeholder","slot":{"type":"message_content","contentIndex":"0"}}]}"""
        assertEquals(golden, BusinessJson.encode(ser, snapshot))
        assertEquals(snapshot, BusinessJson.decode(ser, golden))
        assertEquals("""{"type":"compacting"}""", BusinessJson.encode(ser, AgentStateSnapshot.Compacting))
        assertEquals("""{"type":"request_started"}""", BusinessJson.encode(ser, AgentStateSnapshot.RequestStarted))
        assertEquals(
            """{"type":"request_message","nonce":42}""",
            Json.encodeToString(AgentStateValue.serializer(), AgentStateValue.RequestResponse.Message(42)),
        )
    }

    @Test
    fun unknownIsOnlyVisibleStateIncludingJsonNull() {
        val ser = AgentStateSnapshot.serializer()
        val wire = """{"type":"request_unknown","nonce":"0","presentation":{"diagnostic":{"payload":null}},"parts":[]}"""
        val value = AgentStateSnapshot.ActiveOutput.Unknown(
            0L, OutputPresentation.Unknown(OutputPresentation.UnknownDiagnostic(JsonNull)), emptyList(),
        )
        assertEquals(value, BusinessJson.decode(ser, wire))
        assertEquals(wire, BusinessJson.encode(ser, value))
        val unknown = value.copy(presentation = OutputPresentation.Unknown(null))
        assertEquals("""{"type":"request_unknown","nonce":"0","presentation":{"diagnostic":null},"parts":[]}""",
            BusinessJson.encode(ser, unknown))
    }

    @Test
    fun oauthExactStateAndOnlyStartHasChallenge() {
        val start = OAuthAttemptStarted(
            AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
            OAuthChallenge.BrowserRedirect("https://example.invalid/?state=x"),
        )
        val startJson = """{"ref":"AAAAAAAAAAAAAAAAAAAAAA","challenge":{"type":"browser_redirect","url":"https://example.invalid/?state=x"}}"""
        assertEquals(startJson, BusinessJson.encode(OAuthAttemptStarted.serializer(), start))
        assertEquals(start, BusinessJson.decode(OAuthAttemptStarted.serializer(), startJson))
        val deviceStart = OAuthAttemptStarted(
            AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
            OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "ABCD-1234"),
        )
        val deviceStartJson = """{"ref":"AAAAAAAAAAAAAAAAAAAAAA","challenge":{"type":"device_code","verificationUrl":"https://auth.openai.com/codex/device","userCode":"ABCD-1234"}}"""
        assertEquals(deviceStartJson, BusinessJson.encode(OAuthAttemptStarted.serializer(), deviceStart))
        assertEquals(deviceStart, BusinessJson.decode(OAuthAttemptStarted.serializer(), deviceStartJson))
        val ser = OAuthAttemptState.serializer()
        val done = OAuthAttemptState.Failed(OAuthAttemptFailureReason.PersistenceFailed)
        val wire = """{"type":"failed","reason":"persistence_failed"}"""
        assertEquals(wire, BusinessJson.encode(ser, done))
        assertEquals(done, BusinessJson.decode(ser, wire))
        assertIs<OAuthAttemptState.Terminal>(BusinessJson.decode(ser, """{"type":"outcome_unknown"}"""))
        assertEquals(OAuthAttemptState.WaitingForCallback, BusinessJson.decode(ser, """{"type":"waiting_for_callback"}"""))
    }
}
