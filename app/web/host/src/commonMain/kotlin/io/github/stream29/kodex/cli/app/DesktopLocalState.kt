package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.LocalStorageValidationException
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DesktopLocalStatePath = "/api/v1/local-state"

internal fun isDesktopLocalStatePath(path: String): Boolean =
    path == DesktopLocalStatePath || path.startsWith("$DesktopLocalStatePath/")

private val localAddress = Regex("$DesktopLocalStatePath/(device|backend)/([a-z][a-z0-9._-]{0,63})(?:/([a-zA-Z0-9._:-]{1,128}))?")
// A 64 KiB string can expand sixfold in JSON when every byte is an escaped control character.
private const val MaxValueBodyBytes = 6 * 65_536L + 64

internal suspend fun ApplicationCall.serveDesktopLocalState(
    store: ClientLocalStore,
    normalizedBackendUrl: String,
    secrets: List<String>,
) {
    val address = localAddress.matchEntire(request.uri)
        ?: return respondText("Invalid local-state address: expected a device or backend scope, namespace and optional key.",
            status = HttpStatusCode.BadRequest)
    val (scopeKind, namespace, key) = address.destructured
    if (namespace.startsWith("desktop.")) return respond(HttpStatusCode.Forbidden)
    if (key == "." || key == "..") return respondText("Invalid local-state key: '.' and '..' are reserved.",
        status = HttpStatusCode.BadRequest)
    val scope = if (scopeKind == "device") LocalStorageScope.Device
        else LocalStorageScope.Backend(desktopAssetSha256(normalizedBackendUrl.encodeToByteArray()))
    try {
        when (request.local.method) {
            HttpMethod.Get -> {
                if (key.isNotEmpty()) return respond(HttpStatusCode.MethodNotAllowed)
                val entries = store.getNamespace(scope, namespace)
                val result = buildJsonObject { put("entries", JsonObject(entries.mapValues { JsonPrimitive(it.value) })) }
                respondText(result.toString(), ContentType.Application.Json)
            }
            HttpMethod.Put -> {
                if (key.isEmpty()) return respond(HttpStatusCode.MethodNotAllowed)
                if (request.contentType().withoutParameters() != ContentType.Application.Json) {
                    return respond(HttpStatusCode.UnsupportedMediaType)
                }
                val value = try {
                    val bytes = receiveChannel().readBuffer(MaxValueBodyBytes + 1).readByteArray()
                    if (bytes.size > MaxValueBodyBytes) {
                        return respondText("Local-state request body exceeds $MaxValueBodyBytes bytes.",
                            status = HttpStatusCode.PayloadTooLarge)
                    }
                    val root = DesktopDiagnosticJson.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                    val field = root?.get("value") as? JsonPrimitive
                    require(root?.size == 1 && field?.isString == true) { "Expected a JSON object containing only a string 'value'." }
                    field.content
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    return respondText("Invalid local-state request body: ${failure.desktopDiagnostic(secrets)}",
                        status = HttpStatusCode.BadRequest)
                }
                store.put(scope, namespace, key, value)
                respond(HttpStatusCode.NoContent)
            }
            HttpMethod.Delete -> {
                if (key.isEmpty()) return respond(HttpStatusCode.MethodNotAllowed)
                store.delete(scope, namespace, key)
                respond(HttpStatusCode.NoContent)
            }
            else -> respond(HttpStatusCode.MethodNotAllowed)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val status = when (failure) {
            is LocalStorageValidationException -> HttpStatusCode.BadRequest
            is LocalStorageCapacityException -> HttpStatusCode.Conflict
            else -> HttpStatusCode.ServiceUnavailable
        }
        val target = "${request.local.method} $scopeKind/$namespace" + if (key.isEmpty()) "" else "/$key"
        respondText("Local-state operation failed for ${target.redactDesktopCredentials(secrets)}: ${failure.desktopDiagnostic(secrets)}",
            status = status)
    }
}
