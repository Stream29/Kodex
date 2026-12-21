package io.github.stream29.kodex.cli.runtimeconfiguration

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

val runtimeConfigurationDropdownsTest by testSuite {
    test("two-arg remember completes initial composition for non-null and null owners without recursing") {
        runMosaicTest {
            val owner = Any()
            var captured: RuntimeConfigurationDropdowns? = null
            var opened = 0
            val snapshot = setContentAndSnapshot {
                val dropdowns = RuntimeConfigurationDropdowns.remember(owner) { opened++ }
                captured = dropdowns
                Text("non-null:${dropdowns.model.expanded}")
            }
            assertEquals("non-null:false", snapshot)
            val resolved = assertNotNull(captured)
            assertFalse(resolved.model.expanded)
            assertEquals(0, opened)
        }

        runMosaicTest {
            var captured: RuntimeConfigurationDropdowns? = null
            var opened = 0
            val snapshot = setContentAndSnapshot {
                val dropdowns = RuntimeConfigurationDropdowns.remember(null) { opened++ }
                captured = dropdowns
                Text("null:${dropdowns.model.expanded}")
            }
            assertEquals("null:false", snapshot)
            val resolved = assertNotNull(captured)
            assertFalse(resolved.model.expanded)
            assertEquals(0, opened)
        }
    }

    test("single-arg remember completes without recursing for non-null and null owners") {
        for (owner in listOf<Any?>(Any(), null)) {
            runMosaicTest {
                var captured: RuntimeConfigurationDropdowns? = null
                val initialSnapshot = setContentAndSnapshot {
                    val dropdowns = RuntimeConfigurationDropdowns.remember(owner)
                    captured = dropdowns
                    Text("single:${dropdowns.model.expanded}")
                }
                assertEquals("single:false", initialSnapshot)
                val resolved = assertNotNull(captured)
                assertFalse(resolved.model.expanded)

                resolved.model.expand()
                Snapshot.sendApplyNotifications()
                assertTrue(resolved.model.expanded)
                assertEquals("single:true", awaitSnapshot())

                resolved.model.dismiss()
                Snapshot.sendApplyNotifications()
                assertFalse(resolved.model.expanded)
                assertEquals("single:false", awaitSnapshot())
            }
        }
    }

    test("same owner reuses instances and expanded state across recompositions and invokes latest callback") {
        runMosaicTest {
            val owner = Any()
            val events = mutableListOf<String>()
            var tick by mutableIntStateOf(0)
            var callbackVersion by mutableIntStateOf(1)
            var captured: RuntimeConfigurationDropdowns? = null
            var onOpen by mutableStateOf<() -> Unit>({ events += "v1:${captured?.model?.expanded}" })

            val initialSnapshot = setContentAndSnapshot {
                val dropdowns = RuntimeConfigurationDropdowns.remember(owner, onOpen)
                captured = dropdowns
                Text("tick=$tick cb=$callbackVersion expanded=${dropdowns.model.expanded}")
            }
            assertEquals("tick=0 cb=1 expanded=false", initialSnapshot)
            val initialDropdowns = assertNotNull(captured)
            val initialModel = initialDropdowns.model
            assertFalse(initialModel.expanded)
            assertEquals(emptyList(), events)

            tick = 1
            Snapshot.sendApplyNotifications()
            assertEquals("tick=1 cb=1 expanded=false", awaitSnapshot())
            assertSame(initialDropdowns, captured)
            assertSame(initialModel, assertNotNull(captured).model)
            assertFalse(initialModel.expanded)
            assertEquals(emptyList(), events)

            callbackVersion = 2
            onOpen = { events += "v2:${initialModel.expanded}" }
            Snapshot.sendApplyNotifications()
            assertEquals("tick=1 cb=2 expanded=false", awaitSnapshot())
            assertSame(initialDropdowns, captured)
            assertSame(initialModel, assertNotNull(captured).model)
            assertFalse(initialModel.expanded)
            assertEquals(emptyList(), events)

            initialModel.expand()
            assertEquals(listOf("v2:false"), events)
            assertTrue(initialModel.expanded)
            Snapshot.sendApplyNotifications()
            assertEquals("tick=1 cb=2 expanded=true", awaitSnapshot())
            assertSame(initialDropdowns, captured)
            assertSame(initialModel, assertNotNull(captured).model)

            tick = 2
            Snapshot.sendApplyNotifications()
            assertEquals("tick=2 cb=2 expanded=true", awaitSnapshot())
            assertSame(initialDropdowns, captured)
            assertSame(initialModel, assertNotNull(captured).model)
            assertTrue(initialModel.expanded)
            assertEquals(listOf("v2:false"), events)

            callbackVersion = 3
            onOpen = { events += "v3:${initialModel.expanded}" }
            Snapshot.sendApplyNotifications()
            assertEquals("tick=2 cb=3 expanded=true", awaitSnapshot())
            assertSame(initialDropdowns, captured)
            assertSame(initialModel, assertNotNull(captured).model)
            assertTrue(initialModel.expanded)
            assertEquals(listOf("v2:false"), events)

            initialModel.expand()
            assertTrue(initialModel.expanded)
            assertEquals(listOf("v2:false"), events)

            initialModel.dismiss()
            assertFalse(initialModel.expanded)
            Snapshot.sendApplyNotifications()
            assertEquals("tick=2 cb=3 expanded=false", awaitSnapshot())
            assertSame(initialDropdowns, captured)
            assertSame(initialModel, assertNotNull(captured).model)

            initialModel.expand()
            assertEquals(listOf("v2:false", "v3:false"), events)
            assertTrue(initialModel.expanded)
            Snapshot.sendApplyNotifications()
            assertEquals("tick=2 cb=3 expanded=true", awaitSnapshot())
            assertSame(initialDropdowns, captured)
            assertSame(initialModel, assertNotNull(captured).model)
        }
    }

    test("switching owner discards prior expanded state and creates fresh instances across A, B, null, and A") {
        runMosaicTest {
            val ownerA = Any()
            val ownerB = Any()
            val openedFor = mutableListOf<String>()
            var owner by mutableStateOf<Any?>(ownerA)
            var ownerLabel by mutableStateOf("A1")
            var captured: RuntimeConfigurationDropdowns? = null

            val snapshotA1 = setContentAndSnapshot {
                val label = ownerLabel
                val dropdowns = RuntimeConfigurationDropdowns.remember(owner) { openedFor += label }
                captured = dropdowns
                Text("owner=$label expanded=${dropdowns.model.expanded}")
            }
            assertEquals("owner=A1 expanded=false", snapshotA1)
            val dropdownsA1 = assertNotNull(captured)
            val modelA1 = dropdownsA1.model
            assertFalse(modelA1.expanded)

            modelA1.expand()
            assertTrue(modelA1.expanded)
            assertEquals(listOf("A1"), openedFor)
            Snapshot.sendApplyNotifications()
            assertEquals("owner=A1 expanded=true", awaitSnapshot())

            owner = ownerB
            ownerLabel = "B"
            Snapshot.sendApplyNotifications()
            assertEquals("owner=B expanded=false", awaitSnapshot())
            val dropdownsB = assertNotNull(captured)
            val modelB = dropdownsB.model
            assertNotSame(dropdownsA1, dropdownsB)
            assertNotSame(modelA1, modelB)
            assertFalse(modelB.expanded)

            modelB.expand()
            assertTrue(modelB.expanded)
            assertEquals(listOf("A1", "B"), openedFor)
            Snapshot.sendApplyNotifications()
            assertEquals("owner=B expanded=true", awaitSnapshot())

            owner = null
            ownerLabel = "null"
            Snapshot.sendApplyNotifications()
            assertEquals("owner=null expanded=false", awaitSnapshot())
            val dropdownsNull = assertNotNull(captured)
            val modelNull = dropdownsNull.model
            assertNotSame(dropdownsA1, dropdownsNull)
            assertNotSame(modelA1, modelNull)
            assertNotSame(dropdownsB, dropdownsNull)
            assertNotSame(modelB, modelNull)
            assertFalse(modelNull.expanded)

            modelNull.expand()
            assertTrue(modelNull.expanded)
            assertEquals(listOf("A1", "B", "null"), openedFor)
            Snapshot.sendApplyNotifications()
            assertEquals("owner=null expanded=true", awaitSnapshot())

            owner = ownerA
            ownerLabel = "A2"
            Snapshot.sendApplyNotifications()
            assertEquals("owner=A2 expanded=false", awaitSnapshot())
            val dropdownsA2 = assertNotNull(captured)
            val modelA2 = dropdownsA2.model
            assertNotSame(dropdownsA1, dropdownsA2)
            assertNotSame(modelA1, modelA2)
            assertNotSame(dropdownsB, dropdownsA2)
            assertNotSame(modelB, modelA2)
            assertNotSame(dropdownsNull, dropdownsA2)
            assertNotSame(modelNull, modelA2)
            assertFalse(modelA2.expanded)

            modelA2.expand()
            assertTrue(modelA2.expanded)
            assertEquals(listOf("A1", "B", "null", "A2"), openedFor)
            Snapshot.sendApplyNotifications()
            assertEquals("owner=A2 expanded=true", awaitSnapshot())
        }
    }
}
