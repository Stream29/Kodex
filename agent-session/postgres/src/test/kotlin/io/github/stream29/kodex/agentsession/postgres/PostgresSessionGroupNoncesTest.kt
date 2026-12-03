@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals

val postgresSessionGroupNoncesTest by testSuite {
    test("only affected (environmentId, cwd) group watchers change; identical cwd on another environment stays untouched") {
        runTest {
            val unset = SessionCatalogGroup(null, TestDaemonId)
            val groupA = SessionCatalogGroup("/a", TestDaemonId)
            val notifier = SessionGroupNonces()
            val groups = mutableListOf<Long>()
            val unsetEvents = mutableListOf<Long>()
            val folderEvents = mutableListOf<Long>()
            val otherFolderEvents = mutableListOf<Long>()
            val listWatch = launch { notifier.groups.collect { groups += it } }
            val unsetWatch = launch { notifier.group(null, TestDaemonId).collect { unsetEvents += it } }
            val folderWatch = launch { notifier.group("/a", TestDaemonId).collect { folderEvents += it } }
            val otherWatch = launch { notifier.group("/a", "env-b").collect { otherFolderEvents += it } }
            runCurrent()
            notifier.committed(setOf(groupA), emptyMap())
            runCurrent()
            assertEquals(listOf(0L, 1L), groups)
            assertEquals(listOf(0L, 1L), folderEvents)
            assertEquals(listOf(0L), otherFolderEvents)
            assertEquals(listOf(0L), unsetEvents)
            notifier.committed(setOf(unset), emptyMap())
            runCurrent()
            assertEquals(listOf(0L, 1L, 2L), groups)
            assertEquals(listOf(0L, 2L), unsetEvents)
            assertEquals(listOf(0L), otherFolderEvents)
            assertEquals(2L, notifier.group(null, TestDaemonId).first())
            unsetWatch.cancelAndJoin()
            // Re-subscribing after pruning never recycles below current epoch.
            assertEquals(2L, notifier.group(null, TestDaemonId).first())
            folderWatch.cancelAndJoin()
            otherWatch.cancelAndJoin()
            listWatch.cancelAndJoin()
        }
    }

    test("running rows always update; a second running root in the same group leaves the heads alone") {
        runTest {
            val unset = SessionCatalogGroup(null, TestDaemonId)
            val notifier = SessionGroupNonces()
            val groups = mutableListOf<Long>()
            val page = mutableListOf<Long>()
            val listWatch = launch { notifier.groups.collect { groups += it } }
            val pageWatch = launch { notifier.group(null, TestDaemonId).collect { page += it } }
            runCurrent()
            notifier.runningChanged(mapOf(AgentId(1) to unset))
            runCurrent()
            notifier.runningChanged(mapOf(AgentId(1) to unset, AgentId(2) to unset))
            runCurrent()
            notifier.runningChanged(mapOf(AgentId(2) to unset))
            runCurrent()
            notifier.runningChanged(emptyMap())
            runCurrent()
            assertEquals(listOf(0L, 1L, 4L), groups)
            assertEquals(listOf(0L, 1L, 2L, 3L, 4L), page)
            pageWatch.cancelAndJoin()
            listWatch.cancelAndJoin()
        }
    }

    test("resynced invalidates heads and ALL observed pages") {
        runTest {
            val groupB = SessionCatalogGroup("/b", TestDaemonId)
            val notifier = SessionGroupNonces()
            val groups = mutableListOf<Long>()
            val unsetPage = mutableListOf<Long>()
            val pageA = mutableListOf<Long>()
            val pageB = mutableListOf<Long>()
            val listWatch = launch { notifier.groups.collect { groups += it } }
            val unsetWatch = launch { notifier.group(null, TestDaemonId).collect { unsetPage += it } }
            val watchA = launch { notifier.group("/a", TestDaemonId).collect { pageA += it } }
            val watchB = launch { notifier.group("/b", TestDaemonId).collect { pageB += it } }
            runCurrent()

            notifier.resynced(mapOf(AgentId(1) to groupB))
            runCurrent()
            assertEquals(listOf(0L, 1L), groups)
            assertEquals(listOf(0L, 1L), unsetPage)
            assertEquals(listOf(0L, 1L), pageA)
            assertEquals(listOf(0L, 1L), pageB)

            notifier.resynced(emptyMap())
            runCurrent()
            assertEquals(listOf(0L, 1L, 2L), groups)
            assertEquals(listOf(0L, 1L, 2L), unsetPage)
            assertEquals(listOf(0L, 1L, 2L), pageA)
            assertEquals(listOf(0L, 1L, 2L), pageB)

            unsetWatch.cancelAndJoin()
            watchA.cancelAndJoin()
            watchB.cancelAndJoin()
            listWatch.cancelAndJoin()
        }
    }
}
