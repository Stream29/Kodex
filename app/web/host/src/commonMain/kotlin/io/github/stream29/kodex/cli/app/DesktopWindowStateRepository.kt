package io.github.stream29.kodex.cli.app

import dev.kauri.framework.WindowDisplayMode
import dev.kauri.framework.WindowPlacement
import dev.kauri.framework.WindowPosition
import dev.kauri.framework.WindowSize
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class DesktopWindowStateRepository(
    private val store: ClientLocalStore,
    private val reportFailure: (String) -> Unit = ::logDesktopDiagnostic,
) {
    suspend fun load(): WindowPlacement =
        onFailure("load", null) { store.get(LocalStorageScope.Device, Namespace, Key)?.let(::decode) } ?: DefaultPlacement

    /** Returns false on storage failure so the caller can retry the latest placement at shutdown. */
    suspend fun save(placement: WindowPlacement): Boolean = onFailure("save", false) {
        val value = buildJsonObject {
            put("version", Version)
            put("width", placement.normalSize.width)
            put("height", placement.normalSize.height)
            placement.normalPosition?.let {
                put("x", it.x)
                put("y", it.y)
            }
            put("maximized", placement.mode == WindowDisplayMode.Maximized)
        }
        store.put(LocalStorageScope.Device, Namespace, Key, value.toString())
        true
    }

    private inline fun <T> onFailure(operation: String, fallback: T, action: () -> T): T = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        reportFailure("Could not $operation window placement ($Namespace/$Key): ${failure.desktopDiagnostic()}")
        fallback
    }
}

private const val Namespace = "desktop.window"
private const val Key = "main"
private const val Version = 1
private val DefaultPlacement = WindowPlacement(WindowSize(1180, 860))
private val PlacementFields = setOf("version", "width", "height", "x", "y", "maximized")
private val JsonInteger = Regex("-?(0|[1-9][0-9]*)")

private fun decode(value: String): WindowPlacement {
    val fields = DesktopDiagnosticJson.parseToJsonElement(value) as? JsonObject
        ?: error("Expected a window placement JSON object.")
    require(PlacementFields.containsAll(fields.keys)) { "Window placement has unknown fields." }
    fun integer(key: String): Int = requireNotNull(fields.integer(key)) { "Expected an integer '$key' field." }
    val version = integer("version")
    require(version == Version) { "Unsupported window placement version $version (expected $Version)." }
    val width = integer("width")
    val height = integer("height")
    require(width > 0 && height > 0) { "Window placement width and height must be positive ($width × $height)." }
    val position = if ("x" in fields || "y" in fields) {
        WindowPosition(integer("x"), integer("y"))
    } else {
        null
    }
    val mode = when (fields.literal("maximized")) {
        "true" -> WindowDisplayMode.Maximized
        "false" -> WindowDisplayMode.Normal
        else -> error("Expected a boolean 'maximized' field.")
    }
    return WindowPlacement(WindowSize(width, height), position, mode)
}

private fun JsonObject.literal(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content

private fun JsonObject.integer(key: String): Int? =
    literal(key)?.takeIf(JsonInteger::matches)?.toIntOrNull()
