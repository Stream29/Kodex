package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import dev.kauri.framework.WindowDisplayMode
import dev.kauri.framework.WindowPlacement
import dev.kauri.framework.WindowPosition
import dev.kauri.framework.WindowSize
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreLocation
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.inMemoryClientLocalStore
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private val DefaultPlacement = WindowPlacement(WindowSize(1180, 860))

val desktopWindowStateRepositoryTest by testSuite {
    test("persists normal bounds and maximized mode across store reopen") {
        val placement = WindowPlacement(WindowSize(1440, 900), WindowPosition(-1200, 0), WindowDisplayMode.Maximized)
        val fs = SystemFileSystem
        val root = Path(SystemTemporaryDirectory, "kodex-window-state-${Uuid.random()}")
        fs.createDirectories(root)
        val location = ClientLocalStoreLocation.File(Path(root, "client-state.db").toString())
        try {
            openClientLocalStore(location).use { store ->
                assertTrue(DesktopWindowStateRepository(store).save(placement))
            }
            openClientLocalStore(location).use { store ->
                assertEquals(placement, DesktopWindowStateRepository(store).load())
                val payload = assertNotNull(store.get(LocalStorageScope.Device, "desktop.window", "main"))
                assertEquals(
                    Json.parseToJsonElement("""{"version":1,"width":1440,"height":900,"x":-1200,"y":0,"maximized":true}"""),
                    Json.parseToJsonElement(payload),
                )
            }
        } finally {
            fs.list(root).forEach { fs.delete(it) }
            fs.delete(root)
        }
    }

    test("omits both coordinates when the position is unavailable") {
        inMemoryClientLocalStore().use { store ->
            val repository = DesktopWindowStateRepository(store)
            val placement = WindowPlacement(WindowSize(800, 600))
            assertTrue(repository.save(placement))
            assertEquals(placement, repository.load())
            val payload = assertNotNull(store.get(LocalStorageScope.Device, "desktop.window", "main"))
            assertEquals(
                Json.parseToJsonElement("""{"version":1,"width":800,"height":600,"maximized":false}"""),
                Json.parseToJsonElement(payload),
            )
        }
    }

    test("uses the default when there is no saved placement") {
        inMemoryClientLocalStore().use { store ->
            assertEquals(DefaultPlacement, DesktopWindowStateRepository(store).load())
        }
    }

    test("rejects corrupt JSON") {
        assertFallback("{", "[]")
    }

    test("rejects an unknown or missing schema version") {
        assertFallback(
            """{"version":2,"width":800,"height":600,"maximized":false}""",
            """{"width":800,"height":600,"maximized":false}""",
        )
    }

    test("rejects partial or null coordinates") {
        assertFallback(
            """{"version":1,"width":800,"height":600,"x":0,"maximized":false}""",
            """{"version":1,"width":800,"height":600,"y":0,"maximized":false}""",
            """{"version":1,"width":800,"height":600,"x":null,"y":null,"maximized":false}""",
        )
    }

    test("rejects invalid dimensions and non-boolean mode") {
        assertFallback(
            """{"version":1,"width":0,"height":600,"maximized":false}""",
            """{"version":1,"width":800,"height":-1,"maximized":false}""",
            """{"version":1,"width":"800","height":600,"maximized":false}""",
            """{"version":1,"width":800,"height":2147483648,"maximized":false}""",
            """{"version":1,"width":800,"height":600,"maximized":"false"}""",
            """{"version":1,"width":800,"height":600}""",
        )
    }

    test("uses the default and reports an unsuccessful save when the store is unavailable") {
        val store = inMemoryClientLocalStore()
        store.close()
        val messages = mutableListOf<String>()
        val repository = DesktopWindowStateRepository(store) { messages += it }
        assertEquals(DefaultPlacement, repository.load())
        assertFalse(repository.save(WindowPlacement(WindowSize(800, 600))))
        assertEquals(2, messages.size)
        assertTrue("load window placement" in messages[0] && "closed" in messages[0])
        assertTrue("save window placement" in messages[1] && "closed" in messages[1])
    }
}

private suspend fun assertFallback(vararg payloads: String) {
    inMemoryClientLocalStore().use { store ->
        val messages = mutableListOf<String>()
        val repository = DesktopWindowStateRepository(store) { messages += it }
        for (payload in payloads) {
            store.put(LocalStorageScope.Device, "desktop.window", "main", payload)
            assertEquals(DefaultPlacement, repository.load(), payload)
        }
        assertEquals(payloads.size, messages.size)
        assertTrue(messages.all { "load window placement (desktop.window/main)" in it })
    }
}
