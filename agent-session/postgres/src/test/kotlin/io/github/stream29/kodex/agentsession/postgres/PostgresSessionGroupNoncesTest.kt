@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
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
            val unset = SessionCatalogGroup(null, "local")
            val localA = SessionCatalogGroup("/a", "local")
            val remoteA = SessionCatalogGroup("/a", "env-b")
            val notifier = SessionGroupNonces(mapOf(unset to 7L, remoteA to 3L))
            val groups = mutableListOf<Long>()
            val unsetEvents = mutableListOf<Long>()
            val localFolder = mutableListOf<Long>()
            val remoteFolder = mutableListOf<Long>()
            val listWatch = launch { notifier.groups.collect { groups += it } }
            val unsetWatch = launch { notifier.group(null).collect { unsetEvents += it } }
            val localWatch = launch { notifier.group("/a", "local").collect { localFolder += it } }
            val remoteWatch = launch { notifier.group("/a", "env-b").collect { remoteFolder += it } }
            runCurrent()
            notifier.committed(mapOf(localA to 8L), emptyMap())
            runCurrent()
            assertEquals(listOf(0L, 1L), groups)
            assertEquals(listOf(0L, 1L), localFolder)
            assertEquals(listOf(0L), remoteFolder)
            assertEquals(listOf(0L), unsetEvents)
            notifier.committed(mapOf(unset to null), emptyMap())
            runCurrent()
            assertEquals(listOf(0L, 1L, 2L), groups)
            assertEquals(listOf(0L, 2L), unsetEvents)
            assertEquals(listOf(0L), remoteFolder)
            assertEquals(2L, notifier.group(null).first())
            unsetWatch.cancelAndJoin()
            assertEquals(0L, notifier.group(null).first())
            localWatch.cancelAndJoin()
            remoteWatch.cancelAndJoin()
            listWatch.cancelAndJoin()
        }
    }

    test("running rows always update; a second running root in the same group leaves the heads alone") {
        runTest {
            val unset = SessionCatalogGroup(null, "local")
            val notifier = SessionGroupNonces(emptyMap())
            val groups = mutableListOf<Long>()
            val page = mutableListOf<Long>()
            val listWatch = launch { notifier.groups.collect { groups += it } }
            val pageWatch = launch { notifier.group(null).collect { page += it } }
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

    test("remote reconciliation invalidates only groups with a changed nonce or aggregate running state") {
        runTest {
            val unset = SessionCatalogGroup(null, "local")
            val groupA = SessionCatalogGroup("/a", "local")
            val groupB = SessionCatalogGroup("/b", "local")
            val notifier = SessionGroupNonces(mapOf(unset to 1L, groupA to 2L, groupB to 3L))
            notifier.reconcile(mapOf(unset to 1L, groupA to 4L, groupB to 3L), mapOf(AgentId(1) to groupB))
            assertEquals(1L, notifier.groups.first())
            assertEquals(0L, notifier.group(null).first())
            assertEquals(1L, notifier.group("/a").first())
            assertEquals(1L, notifier.group("/b").first())

            notifier.reconcile(mapOf(unset to 1L, groupA to 4L, groupB to 3L), mapOf(AgentId(2) to groupB))
            assertEquals(1L, notifier.groups.first())
            assertEquals(1L, notifier.group("/b").first())

            notifier.reconcile(mapOf(unset to 1L, groupA to 4L, groupB to 3L), emptyMap())
            assertEquals(2L, notifier.groups.first())
            assertEquals(1L, notifier.group("/a").first())
            assertEquals(2L, notifier.group("/b").first())
        }
    }
}
