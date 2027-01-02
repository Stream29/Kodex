package io.github.stream29.kodex.integrationtest

import io.ktor.http.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.writeStringUtf8
import java.util.ArrayDeque
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal class Gate(val entered: CountDownLatch = CountDownLatch(1), val release: CountDownLatch = CountDownLatch(1))
internal data class TurnPlan(val chunks: List<String>, val mode: String = "ok", val extraOut: Int = 0, val gate: Gate? = null)
internal data class StubRecord(val slot: String, val seq: Int, val body: String, val sentVisible: Boolean, val completed: Boolean)

internal class ResponsesStub(private val apiKey: String) : AutoCloseable {
    private val models = mapOf("slot-a" to "smoke-model-a", "slot-b" to "smoke-model-b")
    private val queues = models.keys.associateWith { ArrayDeque<TurnPlan>() }
    private val seqGen = AtomicInteger(0)
    private val history = ConcurrentHashMap<Int, StubRecord>()
    private val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        routing {
            for (p in listOf("/{slot}/models", "/{slot}/v1/models")) get(p) {
                val model = models[call.parameters["slot"]] ?: return@get call.respondText("{}", status = HttpStatusCode.NotFound)
                if (call.request.headers["Authorization"] != "Bearer $apiKey") return@get call.respondText("{}", status = HttpStatusCode.Unauthorized)
                call.respondText(modelsJson(model), ContentType.Application.Json)
            }
            for (p in listOf("/{slot}/responses", "/{slot}/v1/responses")) post(p) {
                val slot = call.parameters["slot"]?.takeIf { it in models } ?: return@post call.respondText("{}", status = HttpStatusCode.NotFound)
                if (call.request.headers["Authorization"] != "Bearer $apiKey") return@post call.respondText("{}", status = HttpStatusCode.Unauthorized)
                val (raw, seq) = call.receiveText() to seqGen.incrementAndGet()
                history[seq] = StubRecord(slot, seq, raw, false, false)
                val plan = synchronized(queues) { queues.getValue(slot).pollFirst() } ?: return@post call.respondText("no plan", status = HttpStatusCode.InternalServerError)
                val model = (Json.parseToJsonElement(raw).jsonObject["model"] as? JsonPrimitive)?.contentOrNull ?: models.getValue(slot)
                val (rid, itemId, full) = Triple("resp_${slot}_$seq", "msg_resp_${slot}_$seq", plan.chunks.joinToString(""))
                val (inTok, outTok) = maxOf(16, (raw.toByteArray().size + 3) / 4) to (maxOf(4, (full.toByteArray().size + 3) / 4) + plan.extraOut)
                var state = false to false
                try {
                    call.respondBytesWriter(ContentType.Text.EventStream) {
                        suspend fun emit(ev: String, data: JsonObject) {
                            writeStringUtf8("event: $ev\ndata: $data\n\n")
                            flush()
                        }
                        emit("response.created", j("type" to "response.created", "response" to j("id" to rid, "object" to "response", "status" to "in_progress", "model" to model, "output" to JsonArray(emptyList()))))
                        if (plan.mode == "eof_before") return@respondBytesWriter
                        emit("response.output_item.added", j("type" to "response.output_item.added", "output_index" to 0, "item" to j("id" to itemId, "type" to "message", "role" to "assistant", "status" to "in_progress", "content" to JsonArray(emptyList()))))
                        emit("response.content_part.added", j("type" to "response.content_part.added", "item_id" to itemId, "output_index" to 0, "content_index" to 0, "part" to j("type" to "output_text", "text" to "")))
                        plan.chunks.forEachIndexed { idx, chunk ->
                            emit("response.output_text.delta", j("type" to "response.output_text.delta", "item_id" to itemId, "output_index" to 0, "content_index" to 0, "delta" to chunk))
                            state = true to state.second
                            if (idx == 0 && plan.gate != null) {
                                plan.gate.entered.countDown()
                                if (!withContext(Dispatchers.IO) { plan.gate.release.await(20, TimeUnit.SECONDS) }) return@respondBytesWriter
                            }
                        }
                        if (plan.mode == "eof_after") return@respondBytesWriter
                        val item = j("id" to itemId, "type" to "message", "role" to "assistant", "status" to "completed", "content" to JsonArray(listOf(j("type" to "output_text", "text" to full))))
                        emit("response.output_text.done", j("type" to "response.output_text.done", "item_id" to itemId, "output_index" to 0, "content_index" to 0, "text" to full))
                        emit("response.content_part.done", j("type" to "response.content_part.done", "item_id" to itemId, "output_index" to 0, "content_index" to 0, "part" to j("type" to "output_text", "text" to full)))
                        emit("response.output_item.done", j("type" to "response.output_item.done", "output_index" to 0, "item" to item))
                        emit("response.completed", j("type" to "response.completed", "response" to j("id" to rid, "object" to "response", "status" to "completed", "model" to model, "output" to JsonArray(listOf(item)), "usage" to j("input_tokens" to inTok, "output_tokens" to outTok, "total_tokens" to (inTok + outTok)))))
                        state = state.first to true
                    }
                } finally { history[seq] = StubRecord(slot, seq, raw, state.first, state.second) }
            }
        }
    }.start(wait = false)
    val port: Int = runBlocking { server.engine.resolvedConnectors().single().port }
    fun baseUrl(slot: String): String = "http://127.0.0.1:$port/$slot"
    fun enqueue(slot: String, plan: TurnPlan) = synchronized(queues) { queues.getValue(slot).addLast(plan) }
    fun seq(): Int = seqGen.get()
    fun records(slot: String? = null, afterSeq: Int = 0): List<StubRecord> = history.values.filter { it.seq > afterSeq && (slot == null || it.slot == slot) }.sortedBy(StubRecord::seq)
    override fun close() = server.stop(200, 1000)
    private fun j(vararg kv: Pair<String, Any?>): JsonObject = JsonObject(kv.associate { (k, v) -> k to ((v as? JsonElement) ?: (v as? Boolean)?.let(::JsonPrimitive) ?: (v as? Number)?.let(::JsonPrimitive) ?: v?.let { JsonPrimitive(it.toString()) } ?: JsonNull) })
    private fun modelsJson(id: String): String = j("object" to "list", "data" to JsonArray(listOf(j("id" to id, "object" to "model", "display_name" to id, "context_window" to 32000, "max_output_tokens" to 4096, "effective_context_window_percent" to 95, "default_reasoning_level" to "medium", "supported_in_api" to true, "input_modalities" to JsonArray(listOf(JsonPrimitive("text"))), "supported_reasoning_levels" to JsonArray(listOf(j("effort" to "medium", "description" to "Balanced"))))))).toString()
}
