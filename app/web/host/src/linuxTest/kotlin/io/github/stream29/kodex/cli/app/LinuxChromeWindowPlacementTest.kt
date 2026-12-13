@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.chmod
import platform.posix.lstat
import platform.posix.stat
import platform.posix.symlink
import platform.posix.truncate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val FlatKey = "127.0.0.1_/kodex-launch"
private const val OldLeaf = """{"left":0,"top":0,"right":640,"bottom":480,"maximized":false}"""
private const val NewLeaf = """{"left":-4,"top":15,"right":1080,"bottom":740,"maximized":true}"""

val linuxChromeWindowPlacementTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("moves a nested placement to the flat key and prunes all empty ancestors") {
        val root = placementRoot(nestedPlacement(NewLeaf))
        val migrated = assertNotNull(migrateLinuxChromeWindowPlacement(root))
        assertEquals(placementRoot(""""$FlatKey":$NewLeaf"""), migrated)
        assertNull(migrateLinuxChromeWindowPlacement(migrated))
    }

    test("overwrites an older flat placement with the newer nested placement") {
        val root = placementRoot(""""$FlatKey":$OldLeaf,${nestedPlacement(NewLeaf)}""")
        assertEquals(placementRoot(""""$FlatKey":$NewLeaf"""), migrateLinuxChromeWindowPlacement(root))
    }

    test("consumes the nested placement even when its value equals the flat placement") {
        val root = placementRoot(""""$FlatKey":$NewLeaf,${nestedPlacement(NewLeaf)}""")
        assertEquals(placementRoot(""""$FlatKey":$NewLeaf"""), migrateLinuxChromeWindowPlacement(root))
    }

    test("a flat placement alone needs no repair") {
        assertNull(migrateLinuxChromeWindowPlacement(placementRoot(""""$FlatKey":$OldLeaf""")))
    }

    test("preserves siblings and their order at each nonempty ancestor") {
        val root = placementRoot(
            """"127":{"at-host":1,"0":{"0":{"1_/kodex-launch":$NewLeaf,"2_/other":$OldLeaf},"at-prefix":2}},"other":3""",
        )
        val migrated = assertNotNull(migrateLinuxChromeWindowPlacement(root))
        val expected = placementRoot(
            """"127":{"at-host":1,"0":{"0":{"2_/other":$OldLeaf},"at-prefix":2}},"other":3,"$FlatKey":$NewLeaf""",
        )
        assertEquals(expected.toString(), migrated.toString())
    }

    test("retains unrelated preferences, original numeric literals, and the entire placement leaf") {
        val leaf = """
            {
              "left":-0,"top":15,"right":1080,"bottom":740,"maximized":false,
              "work_area_left":0,"work_area_top":4,"work_area_right":1920,"work_area_bottom":1080,
              "future":{"fraction":1.23000e+17}
            }
        """.trimIndent()
        val root = jsonObject("""
            {
              "large":18446744073709551617,
              "browser":{"window_placement":{"bottom":900},"app_window_placement":{"$FlatKey":$OldLeaf,${nestedPlacement(leaf)}},"fraction":-2.500e-4},
              "protection":{"macs":{"browser":"unchanged"}}
            }
        """.trimIndent())
        val migrated = assertNotNull(migrateLinuxChromeWindowPlacement(root))
        val browser = assertIs<JsonObject>(root["browser"])
        val migratedBrowser = assertIs<JsonObject>(migrated["browser"])
        val expected = jsonObject("""
            {
              "large":18446744073709551617,
              "browser":{"window_placement":{"bottom":900},"app_window_placement":{"$FlatKey":$leaf},"fraction":-2.500e-4},
              "protection":{"macs":{"browser":"unchanged"}}
            }
        """.trimIndent())
        assertEquals(expected.toString(), migrated.toString())
        assertSame(root["large"], migrated["large"])
        assertSame(root["protection"], migrated["protection"])
        assertSame(browser["window_placement"], migratedBrowser["window_placement"])
        assertSame(browser["fraction"], migratedBrowser["fraction"])
    }

    test("rejects malformed paths and leaves without overwriting a valid flat placement") {
        val invalidLeaves = listOf(
            "null",
            "[]",
            """{"left":-4,"top":15,"right":1080,"bottom":740}""",
            """{"top":15,"right":1080,"bottom":740,"maximized":true}""",
            NewLeaf.replace("\"right\":1080", "\"right\":-4"),
            NewLeaf.replace("\"bottom\":740", "\"bottom\":14"),
            NewLeaf.replace("\"left\":-4", "\"left\":\"-4\""),
            NewLeaf.replace("\"left\":-4", "\"left\":-4.0"),
            NewLeaf.replace("\"right\":1080", "\"right\":1e3"),
            NewLeaf.replace("\"left\":-4", "\"left\":false"),
            NewLeaf.replace("\"right\":1080", "\"right\":2147483648"),
            NewLeaf.replace("\"maximized\":true", "\"maximized\":\"true\""),
            NewLeaf.replace("\"maximized\":true", "\"maximized\":1"),
        )
        for (leaf in invalidLeaves) {
            val root = placementRoot(""""$FlatKey":$OldLeaf,${nestedPlacement(leaf)}""")
            assertNull(migrateLinuxChromeWindowPlacement(root), leaf)
            assertEquals(jsonObject(OldLeaf), root.placements()[FlatKey])
        }
        for (root in listOf(
            jsonObject("{}"),
            jsonObject("""{"browser":[]}"""),
            jsonObject("""{"browser":{}}"""),
            jsonObject("""{"browser":{"app_window_placement":false}}"""),
            placementRoot(""""$FlatKey":$OldLeaf,"127":{"0":{"0":false}}"""),
            placementRoot(""""$FlatKey":$OldLeaf,"127":{"0":{"0":{"2_/other":$NewLeaf}}}"""),
        )) {
            assertNull(migrateLinuxChromeWindowPlacement(root), root.toString())
        }
    }

    test("missing Preferences is silent and does not create files or directories") {
        chromeFixture { profile, _ ->
            val defaultDir = Path(profile, "Default")
            val failures = mutableListOf<String>()
            repairLinuxChromeWindowPlacement(profile, failures::add)
            assertTrue(SystemCoroutineFileSystem.list(profile).isEmpty())

            SystemCoroutineFileSystem.createDirectories(defaultDir)
            repairLinuxChromeWindowPlacement(profile, failures::add)
            assertTrue(SystemCoroutineFileSystem.list(defaultDir).isEmpty())

            SystemCoroutineFileSystem.delete(defaultDir)
            SystemCoroutineFileSystem.writeString(defaultDir, "not a directory")
            repairLinuxChromeWindowPlacement(profile, failures::add)
            assertEquals("not a directory", SystemCoroutineFileSystem.readString(defaultDir))
            assertTrue(failures.isEmpty())
        }
    }

    test("atomically migrates to a private file without leftovers and does not rewrite it") {
        chromeFixture { profile, _ ->
            val preferences = preferencesFixture(profile, placementRoot(nestedPlacement(NewLeaf)).toString())
            assertEquals(0, chmod(preferences.toString(), 0x1a4u)) // 0644
            val original = preferences.snapshot()
            val failures = mutableListOf<String>()
            repairLinuxChromeWindowPlacement(profile, failures::add)

            val expected = placementRoot(""""$FlatKey":$NewLeaf""").toString()
            val migrated = preferences.snapshot()
            assertEquals(0x180, migrated.mode and 0xfff)
            assertTrue(migrated.inode != original.inode, "Migration must replace the file, not overwrite it in place.")
            assertEquals(expected, SystemCoroutineFileSystem.readString(preferences))
            val defaultDir = Path(profile, "Default")
            assertEquals(setOf(preferences), SystemCoroutineFileSystem.list(defaultDir).toSet())

            repairLinuxChromeWindowPlacement(profile, failures::add)
            assertEquals(migrated, preferences.snapshot())
            assertEquals(expected, SystemCoroutineFileSystem.readString(preferences))
            assertEquals(setOf(preferences), SystemCoroutineFileSystem.list(defaultDir).toSet())
            assertTrue(failures.isEmpty())
        }
    }

    test("malformed JSON is diagnosed without disclosing or changing file contents") {
        chromeFixture { profile, _ ->
            val marker = "private-preferences-marker"
            val malformed = """{"$marker":true "$marker":false}"""
            val preferences = preferencesFixture(profile, malformed)
            val original = preferences.snapshot()
            val failures = mutableListOf<String>()
            repairLinuxChromeWindowPlacement(profile, failures::add)

            val diagnostic = failures.single()
            assertTrue(diagnostic.startsWith("Could not sync Linux Chrome window placement:"))
            assertFalse(diagnostic.contains(marker))
            assertEquals(malformed, SystemCoroutineFileSystem.readString(preferences))
            assertEquals(original, preferences.snapshot())
        }
    }

    test("a symbolic link is diagnosed without touching its target") {
        chromeFixture { profile, _ ->
            val content = placementRoot(nestedPlacement(NewLeaf)).toString()
            val target = Path(profile, "target")
            SystemCoroutineFileSystem.writeString(target, content)
            val original = target.snapshot()
            val defaultDir = Path(profile, "Default")
            SystemCoroutineFileSystem.createDirectories(defaultDir)
            val preferences = Path(defaultDir, "Preferences")
            assertEquals(0, symlink(target.toString(), preferences.toString()))
            val failures = mutableListOf<String>()
            repairLinuxChromeWindowPlacement(profile, failures::add)

            assertTrue(failures.single().contains("symbolic link"))
            assertEquals(S_IFLNK, memScoped {
                val attributes = alloc<stat>()
                assertEquals(0, lstat(preferences.toString(), attributes.ptr))
                attributes.st_mode.toInt() and S_IFMT
            })
            assertEquals(content, SystemCoroutineFileSystem.readString(target))
            assertEquals(original, target.snapshot())
        }
    }

    test("a file larger than 16 MiB is diagnosed and left alone") {
        chromeFixture { profile, _ ->
            val preferences = preferencesFixture(profile, "{}")
            assertEquals(0, truncate(preferences.toString(), 16L * 1024 * 1024 + 1))
            val original = preferences.snapshot()
            val failures = mutableListOf<String>()
            repairLinuxChromeWindowPlacement(profile, failures::add)

            assertTrue(failures.single().contains("exceeds 16 MiB"))
            assertEquals(original, preferences.snapshot())
            assertEquals(setOf(preferences), SystemCoroutineFileSystem.list(Path(profile, "Default")).toSet())
        }
    }
}

private fun jsonObject(content: String): JsonObject = assertIs(DesktopDiagnosticJson.parseToJsonElement(content))

private fun placementRoot(entries: String): JsonObject =
    jsonObject("""{"browser":{"app_window_placement":{$entries}}}""")

private fun nestedPlacement(leaf: String): String = """"127":{"0":{"0":{"1_/kodex-launch":$leaf}}}"""

private fun JsonObject.placements(): JsonObject =
    assertIs(assertIs<JsonObject>(get("browser"))["app_window_placement"])

private suspend fun preferencesFixture(profile: Path, content: String): Path {
    val defaultDir = Path(profile, "Default")
    SystemCoroutineFileSystem.createDirectories(defaultDir)
    return Path(defaultDir, "Preferences").also { SystemCoroutineFileSystem.writeString(it, content, mustCreate = true) }
}

private data class FileSnapshot(val inode: ULong, val mode: Int, val size: Long, val modified: Pair<Long, Long>)

private fun Path.snapshot(): FileSnapshot {
    val path = toString()
    return memScoped {
        val attributes = alloc<stat>()
        assertEquals(0, stat(path, attributes.ptr))
        FileSnapshot(
            attributes.st_ino,
            attributes.st_mode.toInt(),
            attributes.st_size,
            attributes.st_mtim.tv_sec to attributes.st_mtim.tv_nsec,
        )
    }
}
