package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.backend.http.BusinessJson
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class FrontendHttpModelGoldenTest {
    @Test
    fun agentStopRoundTripsThroughAwaitEvents() {
        val serializer = AwaitTriggeredEvent.serializer()
        val stopped = AwaitTriggeredEvent.AgentStopped(12, AwaitAgentPhase.AssistantMessage, 9_007_199_254_740_993L)
        val wire = """{"type":"agent_stopped","agent_id":12,"state":"assistant_message","cache_nonce":"9007199254740993"}"""
        assertEquals(wire, BusinessJson.encode(serializer, stopped))
        assertEquals(stopped, BusinessJson.decode(serializer, wire))
    }

    @Test
    fun currentStateHasNoLiveExecution() {
        val ser = AgentStateSnapshot.serializer()
        for ((kind, state) in listOf(
            "empty" to AgentStateSnapshot.Empty,
            "user_message" to AgentStateSnapshot.UserMessage,
            "assistant_commentary" to AgentStateSnapshot.AssistantCommentary,
            "assistant_final" to AgentStateSnapshot.AssistantFinal,
            "tool_completed" to AgentStateSnapshot.ToolCompleted,
            "compacted" to AgentStateSnapshot.Compacted,
        )) {
            val golden = """{"type":"$kind"}"""
            assertEquals(golden, BusinessJson.encode(ser, state))
            assertEquals(state, BusinessJson.decode(ser, golden))
        }
        assertEquals(
            """{"type":"request_message","nonce":42}""",
            Json.encodeToString(AgentStateValue.serializer(), AgentStateValue.RequestResponse.Message(42)),
        )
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
