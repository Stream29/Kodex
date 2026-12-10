package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AcpV1BridgeCompactTest {
    @Test
    fun availableCommandsUpdateEnablesNativeCompact() = runTest {
        val wire = CompactTransport(advertiseCompact = true)
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            assertEquals("external", bridge.newSession("/repo").externalSessionId)
            assertTrue(bridge.supportsSlashCommand("compact"))
            assertTrue(bridge.supportsSlashCommand("/compact"))
            assertEquals(setOf("compact", "clear"), bridge.availableCommands)
        }
    }

    @Test
    fun nativeCompactAcceptsSilentEndTurnAndKeepsSession() = runTest {
        val wire = CompactTransport(advertiseCompact = true)
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            val opened = bridge.newSession("/repo")
            val result = bridge.compactNative(opened.externalSessionId)

            assertEquals("end_turn", result.stopReason)
            assertNotNull(result.usage)
            assertEquals(120L, result.usage.used)
            assertTrue(bridge.isOpen)
            assertEquals(opened.externalSessionId, wire.calls.last().second.getValue("sessionId").jsonPrimitive.content)
            assertEquals(
                """[{"type":"text","text":"/compact"}]""",
                wire.calls.last().second.getValue("prompt").toString(),
            )
            assertTrue(bridge.supportsSlashCommand("compact"))
        }
    }

    @Test
    fun missingCompactCommandIsNotAdvertised() = runTest {
        val wire = CompactTransport(advertiseCompact = false)
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            bridge.newSession("/repo")
            assertFalse(bridge.supportsSlashCommand("compact"))
        }
    }
}

private class CompactTransport(
    private val advertiseCompact: Boolean,
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val calls = mutableListOf<Pair<String, JsonObject>>()
    override val bridgeId: String = "compact-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val request = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = request.getValue("method").jsonPrimitive.content
        val params = request.getValue("params").jsonObject
        calls += method to params
        when (method) {
            "session/new" -> if (advertiseCompact) {
                incoming.send(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        put("params", buildJsonObject {
                            put("sessionId", "external")
                            put("update", AcpContractJson.parseToJsonElement(
                                """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact"},{"name":"clear"}]}""",
                            ))
                        })
                    }.toString(),
                )
            }
            "session/prompt" -> incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", "session/update")
                    put("params", buildJsonObject {
                        put("sessionId", "external")
                        put("update", AcpContractJson.parseToJsonElement(
                            """{"sessionUpdate":"usage_update","used":120,"size":1000}""",
                        ))
                    })
                }.toString(),
            )
        }
        val result = when (method) {
            "initialize" -> buildJsonObject { put("agentCapabilities", buildJsonObject {}) }
            "session/new" -> buildJsonObject { put("sessionId", "external") }
            "session/prompt" -> buildJsonObject { put("stopReason", "end_turn") }
            else -> buildJsonObject {}
        }
        incoming.send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", request.getValue("id"))
            put("result", result)
        }.toString())
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}
