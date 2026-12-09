package io.github.stream29.kodex.app.cloudbackend

import com.sun.management.UnixOperatingSystemMXBean
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.net.http.HttpClient
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Opt-in loopback-only capacity probe. Intended for comparisons, not production sizing. */
internal object LocalSseCapacityMain {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val versions = HttpClient.Version.entries
        val limits = listOf(64 to 256, 96 to 320)
        val cases = versions.flatMap { version -> limits.map { version to it } }
        val selected = if (args.isEmpty()) cases else cases.filter { (version, limit) ->
            args.contentEquals(arrayOf(version.name, "${limit.first}/${limit.second}"))
        }.also { require(it.isNotEmpty()) { "Expected no arguments, or HTTP_1_1|HTTP_2 followed by 64/256|96/320" } }
        println(
            "java=${Runtime.version()} os=${System.getProperty("os.name")}/${System.getProperty("os.arch")} " +
                "maxHeapBytes=${Runtime.getRuntime().maxMemory()} cpuCount=${Runtime.getRuntime().availableProcessors()} " +
                "fdSoft=${measureProcess("/bin/sh", "-c", "ulimit -Sn")} proxy=none",
        )
        withTimeout(90.seconds) {
            for ((version, limit) in selected) {
                val (perCredential, perInstance) = limit
                val config = CloudBackendServerConfig(sseMaxPerCredential = perCredential, sseMaxPerInstance = perInstance)
                withLocalBusinessSse(version, config, verifyDelay = 1.milliseconds) { fixture, client ->
                    repeat(8) { client.openLocal(fixture, localUnary).use { check(it.status == 200); it.body() } }
                    println("protocol=$version limits=$perCredential/$perInstance settings=${fixture.http2Settings} baseline=${resources()}")
                    ramp(client, fixture, config, version, oneCredential = true, listOf(52, 72, maxOf(72, perCredential + 1)).distinct())
                    ramp(client, fixture, config, version, oneCredential = false, listOf(240, 280, maxOf(280, perInstance + 1)).distinct())
                    println("released=${fixture.subscriptions.snapshot()} resources=${resources()}")
                }
            }
        }
    }
}

private data class ProbeRequest(val credential: Int, val path: String)
private data class ProbeLease(val request: ProbeRequest, val reply: LocalSseReply)

private suspend fun ramp(
    client: HttpClient, fixture: LocalBusinessSseFixture, config: CloudBackendServerConfig,
    version: HttpClient.Version, oneCredential: Boolean, levels: List<Int>,
) {
    val held = ConcurrentLinkedQueue<ProbeLease>()
    val paths = listOf(localModels, localState, localSchedules, localSidebar, localGroup, localUnifiedCatalog, localAgentText)
    val scope = if (oneCredential) "credential" else "instance"
    try {
        var previous = 0
        for (target in levels) {
            val byCredential = if (oneCredential) config.sseMaxPerCredential else config.sseMaxPerInstance
            val kept = minOf(target, byCredential)
            val before = fixture.checks.get()
            val cpuBefore = os.processCpuTime
            val wall = TimeSource.Monotonic.markNow()
            val observationsBefore = fixture.observations.size
            val attempted = (previous until target).map { i ->
                val path = if (i % 23 == 22) "/api/agents/41/state/changes" else paths[i % paths.size]
                ProbeRequest(if (oneCredential) 0 else i % 6, path)
            }
            val first = openBatch(client, fixture, version, attempted, held)
            check(held.size == kept) { "$scope attempted=$target expected=$kept actual=${held.size}" }
            val reason = if (oneCredential) BusinessSseLimitReason.CredentialFull else BusinessSseLimitReason.InstanceFull
            val limits = fixture.observations.drop(observationsBefore).filter { it.sseLimit != null }
            val capacityRejections = attempted.size - first.size
            check(limits.size == capacityRejections && limits.all { it.sseLimit == reason && it.status == 429 })
            val openChecks = fixture.checks.get() - before
            check(openChecks == first.size)
            val openWallMs = wall.elapsedNow().inWholeMilliseconds
            awaitSseState { fixture.subscriptions.snapshot().let { it.open == kept && it.pending == 0 && it.inFlightBytes == 0 } }

            val periodic = TimeSource.Monotonic.markNow()
            fixture.subscriptions.reverifyActive()
            val periodicMs = periodic.elapsedNow().inWholeMilliseconds
            val periodicChecks = fixture.checks.get() - before - openChecks
            check(periodicChecks == held.map { it.request.credential }.toSet().size)

            // Sample the short route while the plateau is occupied, without closing or replacing streams.
            val unary = List(20) {
                val begin = TimeSource.Monotonic.markNow()
                client.openLocal(fixture, localUnary).use {
                    check(it.response.version() == version && it.status == 200 && it.body() == "[]")
                }
                val elapsed = begin.elapsedNow().inWholeNanoseconds / 1e6
                delay(20.milliseconds)
                elapsed
            }
            val updateTargets = held.groupBy { it.request.path }.filterKeys { it in paths.drop(1) }.values.map { it.first() }
            fixture.tick.value++
            for (lease in updateTargets) check(lease.reply.nextEvent().startsWith(eventPrefix(lease.request.path)))
            val usage = fixture.subscriptions.snapshot()
            val cpuPct = (os.processCpuTime - cpuBefore) * 100.0 / wall.elapsedNow().inWholeNanoseconds
            val memory = resources()

            // One bounded simultaneous reconnect per ramp, after the crossed-old-limit plateau.
            var saturatedRetries = 0
            var reconnectMs = 0L
            val reconnect = if (target == levels[1]) {
                delay(1.seconds)
                if (capacityRejections > 0) {
                    val retries = attempted.takeLast(capacityRejections)
                    val beforeRetry = fixture.observations.size
                    check(openBatch(client, fixture, version, retries, held).isEmpty())
                    val rejected = fixture.observations.drop(beforeRetry).filter { it.stage == BusinessStage.End }
                    check(rejected.size == retries.size && rejected.all { it.sseLimit == reason && it.status == 429 })
                    saturatedRetries = retries.size
                }
                val batch = held.take(12)
                val reconnectStart = TimeSource.Monotonic.markNow()
                batch.forEach { lease -> lease.reply.close(); held.remove(lease) }
                awaitSseState(8.seconds) { fixture.subscriptions.snapshot().open == kept - batch.size }
                val resumed = openBatch(client, fixture, version, batch.map { it.request }, held)
                check(resumed.size == batch.size)
                reconnectMs = reconnectStart.elapsedNow().inWholeMilliseconds
                resumed.size
            } else 0
            check(fixture.observations.count { it.stage == BusinessStage.End && it.status == 200 && it.outcome !in
                setOf(BusinessOutcome.Cancelled, BusinessOutcome.Ok) } == 0)
            println(
                "scope=$scope target=$target open=$kept busy=$capacityRejections reason=${reason.takeIf { capacityRejections > 0 }} " +
                    "firstMs=${quartiles(first)} unaryMs=${quartiles(unary)} openedInMs=$openWallMs openChecks=$openChecks " +
                    "periodic=$periodicChecks/${periodicMs}ms saturatedRetryBusy=$saturatedRetries reconnect=$reconnect/${reconnectMs}ms " +
                    "peakPending=${usage.peakPending} peakOpen=${usage.peakOpen} peakFrameBytes=${usage.peakInFlightBytes} " +
                    "connectionsSeen=${fixture.connections.size} cpuPct=${"%.1f".format(Locale.ROOT, cpuPct)} $memory",
            )
            previous = target
        }
    } finally {
        held.forEach { it.reply.close() }
    }
    awaitSseState(8.seconds) { fixture.subscriptions.isIdle() }
}

private suspend fun openBatch(
    client: HttpClient, fixture: LocalBusinessSseFixture, version: HttpClient.Version,
    requests: List<ProbeRequest>, held: ConcurrentLinkedQueue<ProbeLease>,
): List<Double> = coroutineScope {
    requests.chunked(16).flatMap { group ->
        group.map { request ->
            async {
                val begin = TimeSource.Monotonic.markNow()
                val reply = client.openLocal(fixture, request.path, request.credential)
                var keep = false
                try {
                    check(reply.response.version() == version)
                    if (reply.status == 429) {
                        reply.checkHeadError(BusinessErrorCode.BUSY)
                        null
                    } else {
                        check(reply.status == 200) { "${request.path}: ${reply.status} ${reply.body()}" }
                        check(reply.nextEvent().startsWith(eventPrefix(request.path)))
                        val elapsed = begin.elapsedNow().inWholeNanoseconds / 1e6
                        held.add(ProbeLease(request, reply))
                        keep = true
                        elapsed
                    }
                } finally {
                    if (!keep) reply.close()
                }
            }
        }.awaitAll().filterNotNull()
    }
}

private fun eventPrefix(path: String): String = if (path == localAgentText) "event: text\n" else "event: snapshot\n"

private fun quartiles(values: List<Double>): String {
    if (values.isEmpty()) return "-"
    val sorted = values.sorted()
    return listOf(.50, .95, .99).joinToString("/") { p ->
        "%.2f".format(Locale.ROOT, sorted[ceil(p * sorted.size).toInt() - 1])
    }
}

private val os = ManagementFactory.getOperatingSystemMXBean() as UnixOperatingSystemMXBean

private fun resources(): String {
    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
    val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).single { it.name == "direct" }.memoryUsed
    val rssKiB = measureProcess("/bin/ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString())
    return "rssKiB=$rssKiB heapBytes=$heap nioDirectBytes=$direct fd=${os.openFileDescriptorCount}/${os.maxFileDescriptorCount}"
}

private fun measureProcess(vararg command: String): String {
    val process = ProcessBuilder(*command).start()
    val result = process.inputStream.bufferedReader().use { it.readText().trim() }
    check(process.waitFor() == 0)
    return result
}
