package io.github.stream29.kodex.probe

import io.lettuce.core.*
import java.net.*
import java.nio.file.*
import java.time.Duration
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*

internal data class ProbeSample(val finishedNanos: Long, val stampSec: Double, val status: Int, val ttfbSec: Double?)
internal fun parseStatusLine(line: String): Int =
    Regex("""^HTTP/1\.[01] ([1-5]\d{2})(?: .*)?$""").matchEntire(line)?.groupValues?.get(1)?.toInt() ?: error("bad status")
internal fun renderProbeMetrics(results: Map<String, ProbeSample>, nowNanos: Long, maxAgeNanos: Long): String =
    listOf("up" to { s: ProbeSample -> if (s.status in 200..299) "1" else "0" }, "http_status_code" to { s: ProbeSample -> "${s.status}" },
        "ttfb_seconds" to { s: ProbeSample -> s.ttfbSec?.toString() }, "last_attempt_timestamp_seconds" to { s: ProbeSample -> "${s.stampSec}" })
        .joinToString("") { (k, fn) ->
            "# TYPE kodex_probe_$k gauge\n" + results.filterValues { nowNanos - it.finishedNanos < maxAgeNanos }
                .entries.mapNotNull { (ep, s) -> fn(s)?.let { "kodex_probe_$k{endpoint=\"$ep\"} $it\n" } }.joinToString("")
        }
internal fun parseRedisInfo(memory: String, stats: String, cpu: String, errorstats: String): Map<String, String> {
    fun sec(raw: String) = raw.split("\r\n").filter { it.isNotEmpty() && !it.startsWith("#") }.let { rows ->
        rows.associate { l ->
            val idx = l.indexOf(':').also { require(it > 0 && it < l.lastIndex && '\n' !in l && '\r' !in l) }
            l.substring(0, idx) to l.substring(idx + 1)
        }.also { require(it.size == rows.size) }
    }
    fun iv(m: Map<String, String>, k: String) = m[k]?.takeIf { Regex("""^\d+$""").matches(it) }?.toLong() ?: error(k)
    fun dv(m: Map<String, String>, k: String) = m[k]?.takeIf { Regex("""^\d+(?:\.\d+)?$""").matches(it) && it.toDouble().isFinite() } ?: error(k)
    val (mem, st, cp) = Triple(sec(memory), sec(stats), sec(cpu))
    val maxMem = iv(mem, "maxmemory").also { require(it == 256L * 1024L * 1024L) }
    val oom = sec(errorstats).entries.fold(0L) { acc, (k, v) ->
        require(k.startsWith("errorstat_") && k != "errorstat_ERRORSTATS_DISABLED")
        val count = Regex("""^count=(\d+)$""").matchEntire(v)?.groupValues?.get(1)?.toLong() ?: error(k)
        if (k == "errorstat_OOM") count else acc
    }
    return linkedMapOf(
        "used_memory_bytes" to "${iv(mem, "used_memory")}", "maxmemory_bytes" to "$maxMem",
        "rejected_connections_total" to "${iv(st, "rejected_connections")}", "evicted_keys_total" to "${iv(st, "evicted_keys")}",
        "oom_errors_total" to "$oom", "commands_total" to "${iv(st, "total_commands_processed")}",
        "cpu_user_main_thread_seconds_total" to dv(cp, "used_cpu_user_main_thread"), "cpu_sys_main_thread_seconds_total" to dv(cp, "used_cpu_sys_main_thread"),
    )
}
internal fun parseCapacityStat(line: String, observedAtSec: Double): String =
    line.trim().split(' ').map(String::toLong).also { require(it.size == 5 && it.all { n -> n >= 0L } && it[0] > 0L) }.let { p ->
        listOf("total_bytes" to Math.multiplyExact(p[1], p[0]), "available_bytes" to Math.multiplyExact(p[2], p[0]),
            "total_inodes" to p[3], "available_inodes" to p[4], "observed_at_seconds" to observedAtSec)
            .joinToString("") { (k, v) -> "# TYPE kodex_capacity_fs_$k gauge\nkodex_capacity_fs_$k $v\n" }
    }
internal fun resolveRedisHost(opt: String?, env: String?): String = (opt ?: env)?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) } ?: throw IllegalArgumentException("missing --redis-host or KODEX_PROBE_REDIS_HOST")
private fun buildSslContext(caFile: String?): SSLContext = if (caFile.isNullOrBlank()) SSLContext.getDefault() else {
    val ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply { load(null, null) }
    Files.newInputStream(Path.of(caFile)).use { java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(it) }
        .forEachIndexed { i, c -> ks.setCertificateEntry("ca-$i", c) }
    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        .let { tmf -> SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) } }
}
private fun measure(origin: URI, port: Int, path: String, timeoutSec: Double, desktop: Boolean, ssl: SSLContext?): ProbeSample {
    val start = System.nanoTime()
    val deadline = start + (timeoutSec * 1e9).toLong()
    fun remMs(): Int = ((deadline - System.nanoTime()) / 1_000_000L).toInt().also { if (it <= 0) throw SocketTimeoutException() }
    val hostHdr = if ((origin.scheme == "https" && port == 443) || (origin.scheme == "http" && port == 80)) origin.host else "${origin.host}:$port"
    return try { Socket().use { raw ->
        raw.connect(InetSocketAddress(if (desktop) "host.docker.internal" else origin.host, port), remMs())
        val s = if (ssl != null) (ssl.socketFactory.createSocket(raw, origin.host, port, true) as SSLSocket).apply {
            soTimeout = remMs()
            sslParameters = sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                if (!Regex("""^(?:\d{1,3}(?:\.\d{1,3}){3}|\[?[0-9a-fA-F:]+\]?)$""").matches(origin.host)) serverNames = listOf(SNIHostName(origin.host))
            }
            startHandshake()
        } else raw
        s.use { sock ->
            sock.soTimeout = remMs()
            sock.getOutputStream().apply { write("GET $path HTTP/1.1\r\nHost: $hostHdr\r\nUser-Agent: kodex-independent-probe/1\r\nConnection: close\r\n\r\n".toByteArray()) }.flush()
            val first = sock.getInputStream().read().also { if (it < 0) error("eof") }
            val ttfb = (System.nanoTime() - start) / 1e9
            val line = "${Char(first)}" + generateSequence { sock.apply { soTimeout = remMs() }.getInputStream().read().takeIf { it >= 0 && it != '\n'.code } }
                .take(255).filter { it != '\r'.code }.map(::Char).joinToString("")
            ProbeSample(System.nanoTime(), System.currentTimeMillis() / 1000.0, parseStatusLine(line), ttfb)
        }
    } } catch (_: Exception) { ProbeSample(System.nanoTime(), System.currentTimeMillis() / 1000.0, 0, null) }
}
private fun sampleRedis(client: RedisClient, host: String): String = try {
    val started = System.nanoTime()
    val pwPath = Path.of("/run/redis-probe/password").also { require(Files.size(it) in 1L..512L) }
    val uri = RedisURI.Builder.redis(host, 6379)
        .withAuthentication("kodex_probe", Files.readString(pwPath).toCharArray()).withTimeout(Duration.ofSeconds(2)).build()
    client.connect(uri).use { conn ->
        val sync = conn.sync()
        val t0 = System.nanoTime()
        require(sync.ping() == "PONG")
        val vals = linkedMapOf("up" to "1", "ping_seconds" to "${(System.nanoTime() - t0) / 1e9}", "last_success_timestamp_seconds" to "${System.currentTimeMillis() / 1000.0}") +
            parseRedisInfo(sync.info("memory"), sync.info("stats"), sync.info("cpu"), sync.info("errorstats"))
        require(System.nanoTime() - started < 2_000_000_000L)
        vals.entries.joinToString("") { (k, v) -> "# TYPE kodex_redis_$k ${if (k.endsWith("_total")) "counter" else "gauge"}\nkodex_redis_$k $v\n" }
    }
} catch (_: Exception) { "# TYPE kodex_redis_up gauge\nkodex_redis_up 0\n" }
public fun main(args: Array<String>) {
    val (opts, flags) = mutableMapOf<String, String>() to mutableSetOf<String>()
    var i = 0
    while (i < args.size) when (val a = args[i++]) {
        "--base-url", "--listen", "--port", "--interval", "--timeout", "--max-age", "--ca-file", "--redis-host" -> opts[a] = args[i++]
        "--desktop-host", "--redis", "--capacity" -> flags.add(a)
        else -> throw IllegalArgumentException("unsupported arg: $a")
    }
    val origin = URI(requireNotNull(opts["--base-url"] ?: System.getenv("KODEX_PROBE_BASE_URL")))
    val redisHost = if ("--redis" in flags) resolveRedisHost(opts["--redis-host"], System.getenv("KODEX_PROBE_REDIS_HOST")) else null
    val (interval, timeout, maxAge) = Triple(opts["--interval"]?.toDouble() ?: 10.0, opts["--timeout"]?.toDouble() ?: 3.0, opts["--max-age"]?.toDouble() ?: 30.0)
    require(origin.scheme in setOf("http", "https") && !origin.host.isNullOrBlank() && origin.rawUserInfo == null && origin.rawPath in setOf("", "/") && origin.rawQuery == null && origin.rawFragment == null && origin.port in -1..65535 && origin.port != 0)
    require(("--desktop-host" !in flags || origin.scheme == "https") && interval.isFinite() && timeout.isFinite() && maxAge.isFinite() && interval > 0 && timeout > 0 && maxAge > interval + 2 * timeout)
    val originPort = if (origin.port > 0) origin.port else if (origin.scheme == "https") 443 else 80
    val ssl = if (origin.scheme == "https") buildSslContext(opts["--ca-file"] ?: System.getenv("KODEX_PROBE_CA_FILE") ?: System.getenv("SSL_CERT_FILE")) else null
    val (probeMap, redisSnap, capSnap) = Triple(ConcurrentHashMap<String, ProbeSample>(), AtomicReference<Pair<Long, String>?>(null), AtomicReference(""))
    val sched = Executors.newScheduledThreadPool(3)
    val redisClient = if ("--redis" in flags) RedisClient.create().apply {
        options = ClientOptions.builder().protocolVersion(io.lettuce.core.protocol.ProtocolVersion.RESP2).autoReconnect(false)
            .socketOptions(io.lettuce.core.SocketOptions.builder().connectTimeout(Duration.ofSeconds(2)).build()).build()
    } else null
    val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress(opts["--listen"] ?: "127.0.0.1", (opts["--port"]?.toInt() ?: 9115).also { require(it in 1..65535) }), 0).apply {
        createContext("/") { ex -> ex.use { _ ->
            if (ex.requestMethod != "GET" || ex.requestURI.toString() != "/metrics") ex.sendResponseHeaders(404, -1) else {
                val now = System.nanoTime()
                val bytes = (renderProbeMetrics(probeMap, now, (maxAge * 1e9).toLong()) + redisSnap.get()?.takeIf { now - it.first < 30_000_000_000L }?.second.orEmpty() + capSnap.get()).toByteArray()
                ex.responseHeaders.set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        } }
        executor = Executors.newFixedThreadPool(2)
        start()
    }
    sched.scheduleWithFixedDelay({ listOf("/healthz", "/readyz").forEach { probeMap[it] = measure(origin, originPort, it, timeout, "--desktop-host" in flags, ssl) } }, 0L, (interval * 1000).toLong(), TimeUnit.MILLISECONDS)
    if (redisClient != null) sched.scheduleWithFixedDelay({ redisSnap.set(System.nanoTime() to sampleRedis(redisClient, checkNotNull(redisHost))) }, 0L, 15L, TimeUnit.SECONDS)
    if ("--capacity" in flags) sched.scheduleWithFixedDelay({ runCatching {
        val t0 = System.nanoTime()
        val cap = Path.of("/capacity").also { require(Files.isDirectory(it) && Files.getFileStore(it) != Files.getFileStore(it.parent)) }
        val proc = ProcessBuilder("stat", "-f", "-c", "%S %b %a %c %d", cap.toString()).redirectErrorStream(true).start()
        require(proc.waitFor(5L, TimeUnit.SECONDS).also { if (!it) proc.destroyForcibly() } && proc.exitValue() == 0 && System.nanoTime() - t0 < 5_000_000_000L)
        capSnap.set(parseCapacityStat(proc.inputStream.bufferedReader().readText(), System.currentTimeMillis() / 1000.0))
    } }, 0L, 30L, TimeUnit.SECONDS)
    val done = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread { server.stop(1).also { sched.shutdownNow() }.also { redisClient?.shutdown(Duration.ZERO, Duration.ofSeconds(2)) }.also { done.countDown() } })
    done.await()
}
