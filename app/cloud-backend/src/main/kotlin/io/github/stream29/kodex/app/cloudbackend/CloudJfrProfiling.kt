package io.github.stream29.kodex.app.cloudbackend

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.sdk.resources.Resource
import jdk.jfr.FlightRecorder
import jdk.jfr.consumer.RecordingStream
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

private const val EXECUTION = "jdk.ExecutionSample"
private const val ALLOCATION = "jdk.ObjectAllocationSample"
private const val DATA_LOSS = "jdk.DataLoss"

/** Overrides may reduce resource consumption, never raise the hard ceilings. */
internal class JfrLimits {
    private fun limit(name: String, default: Int, range: IntRange = 1..default): Int {
        val raw = System.getenv(name) ?: return default
        return raw.toInt().also { require(it in range) }
    }

    val periodMs = limit("KODEX_JFR_SAMPLE_PERIOD_MS", 10, 10..1000)
    val allocations = limit("KODEX_JFR_ALLOCATION_THROTTLE_PER_SECOND", 512)
    val graceSeconds = limit("KODEX_JFR_GRACE_SECONDS", 10, 0..10)
    val activeBuckets = limit("KODEX_JFR_MAX_ACTIVE_BUCKETS", 4)
    val depth = limit("KODEX_JFR_MAX_STACK_DEPTH", 64)
    val stacks = limit("KODEX_JFR_MAX_UNIQUE_STACKS", 2048)
    val bytes = limit("KODEX_JFR_MAX_ENCODED_BYTES", 1_048_576)
    val queue = limit("KODEX_JFR_MAX_QUEUE", 8)
    val connect = Duration.ofSeconds(limit("KODEX_PYROSCOPE_CONNECT_TIMEOUT_SECONDS", 3).toLong())
    val request = Duration.ofSeconds(limit("KODEX_PYROSCOPE_REQUEST_TIMEOUT_SECONDS", 5).toLong())
    val responseBytes = limit("KODEX_PYROSCOPE_MAX_RESPONSE_BYTES", 65_536).toLong()
}

private fun Resource.profileLabels(): Map<String, String> {
    fun value(key: String) = requireNotNull(getAttribute(AttributeKey.stringKey(key)))
    val service = value("service.name")
    val instance = value("service.instance.id")
    val environment = value("deployment.environment.name")
    val version = value("service.version")
    require(service == "kodex-cloud-backend" && UUID.fromString(instance).toString() == instance)
    require(environment in setOf("isolated", "production"))
    require(version.length <= 128 && version.matches(Regex("""[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.+-]+)?""")))
    return mapOf(
        "deployment_environment_name" to environment,
        "service_instance_id" to instance,
        "service_name" to service,
        "service_version" to version,
    )
}

private class PyroscopePush(otlpToken: String?, private val limits: JfrLimits) {
    private val endpoint = URI.create(requireNotNull(System.getenv("KODEX_PYROSCOPE_PUSH_ENDPOINT"))).run {
        require(scheme.equals("https", ignoreCase = true) && !host.isNullOrBlank())
        require(rawUserInfo == null && rawQuery == null && rawFragment == null)
        require(rawPath.isEmpty() || rawPath == "/")
        require(port == -1 || port in 1..65535)
        resolve("/push.v1.PusherService/Push")
    }
    private val token = requireNotNull(System.getenv("KODEX_PYROSCOPE_BEARER_TOKEN")).also {
        require(it != otlpToken?.trim() && it.length in 1..4096 && it.matches(Regex("[A-Za-z0-9._~+/-]+=*")))
    }
    val client: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .proxy(HttpClient.Builder.NO_PROXY)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(limits.connect)
        .apply { buildPyroscopeSslContext()?.let(::sslContext) }
        .build()

    fun send(body: ByteArray): PushStatus {
        // Even a JVM configured to retry non-idempotent methods cannot obtain a second body.
        val claimed = AtomicBoolean()
        val once = HttpRequest.BodyPublishers.ofInputStream {
            if (claimed.compareAndSet(false, true)) ByteArrayInputStream(body) else null
        }
        val request = HttpRequest.newBuilder(endpoint)
            .header("Content-Type", "application/proto")
            .header("Connect-Protocol-Version", "1")
            .header("Authorization", "Bearer $token")
            .timeout(limits.request)
            .POST(HttpRequest.BodyPublishers.fromPublisher(once, body.size.toLong()))
            .build()
        val handler = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), limits.responseBytes)
        val result = client.sendAsync(request, handler)
        val response = try {
            // Include the entire response body in the deadline, not just receipt of its headers.
            result.get(limits.request.toMillis(), TimeUnit.MILLISECONDS)
        } catch (failure: Exception) {
            result.cancel(true)
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            // Also prevent a delayed first subscription after cancellation.
            return if (claimed.getAndSet(true)) PushStatus.Unknown else PushStatus.Unsent
        }
        val mediaType = response.headers().firstValue("Content-Type").orElse("").substringBefore(';').trim()
        return when {
            response.statusCode() == 200 && mediaType.equals("application/proto", ignoreCase = true) &&
                response.body().isEmpty() -> PushStatus.Confirmed // PushResponse {}
            response.statusCode() in 400..499 && response.statusCode() != 408 -> PushStatus.Rejected
            else -> PushStatus.Unknown // in particular, a gateway failure can follow a successful write
        }
    }
}

/** Optional dedicated mTLS + CA trust context scoped solely to Pyroscope push, without touching JVM global truststores. */
private fun buildPyroscopeSslContext(): SSLContext? {
    val caPath = System.getenv("KODEX_PYROSCOPE_TLS_CA_CERT")?.trim()?.takeIf { it.isNotEmpty() }
    val certPath = System.getenv("KODEX_PYROSCOPE_TLS_CLIENT_CERT")?.trim()?.takeIf { it.isNotEmpty() }
    val keyPath = System.getenv("KODEX_PYROSCOPE_TLS_CLIENT_KEY")?.trim()?.takeIf { it.isNotEmpty() }
    if (caPath == null && certPath == null && keyPath == null) return null
    require(caPath != null && certPath != null && keyPath != null) {
        "KODEX_PYROSCOPE_TLS_CA_CERT, KODEX_PYROSCOPE_TLS_CLIENT_CERT and KODEX_PYROSCOPE_TLS_CLIENT_KEY must all be set together."
    }
    val cf = CertificateFactory.getInstance("X.509")
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    Files.newInputStream(Path.of(caPath)).use { input ->
        cf.generateCertificates(input).forEachIndexed { idx, cert ->
            trustStore.setCertificateEntry("pyroscope-ca-$idx", cert)
        }
    }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }

    val clientChain = Files.newInputStream(Path.of(certPath)).use { input ->
        cf.generateCertificates(input).filterIsInstance<X509Certificate>().toTypedArray()
    }
    require(clientChain.isNotEmpty()) { "Pyroscope client certificate PEM is empty." }
    val privateKey = loadPkcs8PrivateKey(Path.of(keyPath))
    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setKeyEntry("pyroscope-writer", privateKey, CharArray(0), clientChain)
    }
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, CharArray(0)) }

    return SSLContext.getInstance("TLSv1.3").apply {
        init(kmf.keyManagers, tmf.trustManagers, SecureRandom())
    }
}

private fun loadPkcs8PrivateKey(path: Path): PrivateKey {
    val pem = Files.readString(path)
    val base64 = pem.lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("-----") }
        .joinToString("")
    val spec = PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64))
    for (alg in listOf("EC", "RSA", "Ed25519")) {
        runCatching { return KeyFactory.getInstance(alg).generatePrivate(spec) }
    }
    error("Unsupported PKCS#8 private key algorithm in Pyroscope client key.")
}

/** One RecordingStream and one serial sender for the lifetime of this telemetry resource. */
internal class CloudJfrProfiling private constructor(
    private val stream: RecordingStream,
    private val push: PyroscopePush,
    private val labels: Map<String, String>,
    private val limits: JfrLimits,
    meter: Meter,
) : AutoCloseable {
    private val queue = ArrayBlockingQueue<JfrBucket>(limits.queue)
    private val metrics = JfrMetrics(meter, queue)
    private val buckets = JfrBuckets(limits, queue, metrics)
    private val closing = AtomicBoolean()
    private val writer = Thread.ofPlatform().name("kodex-jfr-push").daemon().unstarted(::writeBuckets)

    private fun start() {
        stream.setMaxAge(Duration.ofMinutes(2))
        stream.setMaxSize(32L * 1024 * 1024)
        stream.setOrdered(false)
        stream.setReuse(true)
        stream.enable(EXECUTION).withPeriod(Duration.ofMillis(limits.periodMs.toLong())).withStackTrace()
        stream.enable(ALLOCATION).with("throttle", "${limits.allocations}/s").withStackTrace()
        stream.enable(DATA_LOSS)
        stream.onEvent(EXECUTION) { buckets.accept(it, JfrProfileType.Exec) }
        stream.onEvent(ALLOCATION) { buckets.accept(it, JfrProfileType.Alloc) }
        stream.onEvent(DATA_LOSS) { metrics.drop(JfrDrop.DataLoss) }
        stream.onFlush { buckets.advance() }
        stream.onError { streamFailed() }
        stream.onClose { streamFailed() }
        stream.startAsync()
        writer.start()
    }

    private fun streamFailed() {
        if (!closing.get() && !buckets.stopped) {
            metrics.drop(JfrDrop.DataLoss)
            buckets.stop()
            writer.interrupt()
        }
    }

    private fun stopStream() {
        if (!closing.compareAndSet(false, true)) return
        buckets.stop()
        runCatching { stream.close() }
    }

    private fun writeBuckets() {
        try {
            while (!buckets.stopped || queue.isNotEmpty()) {
                if (Thread.currentThread().isInterrupted) break
                val bucket = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                for ((type, samples) in bucket.profiles) {
                    if (samples.count == 0L) continue
                    if (Thread.currentThread().isInterrupted) {
                        metrics.drop(JfrDrop.Shutdown, samples.count)
                        continue
                    }
                    try {
                        val body = encodeJfrPush(labels, bucket.start, type, samples.stacks, limits.bytes)
                        samples.status = push.send(body)
                        if (Thread.currentThread().isInterrupted) metrics.drop(JfrDrop.Shutdown, samples.count)
                    } catch (_: JfrEncodingLimit) {
                        metrics.drop(JfrDrop.EncodeLimit, samples.count)
                    } catch (_: Exception) {
                        metrics.drop(JfrDrop.DataLoss, samples.count)
                    }
                }
                metrics.settle(bucket)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            stopStream()
            while (true) {
                val bucket = queue.poll() ?: break
                metrics.drop(JfrDrop.Shutdown, bucket.count)
                metrics.settle(bucket)
            }
            push.client.shutdownNow()
        }
    }

    override fun close() {
        stopStream()
        var interrupted = false
        try {
            stream.awaitTermination(Duration.ofMillis(500))
            writer.join(3000)
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            if (writer.isAlive) writer.interrupt()
            push.client.shutdownNow()
        }
        try {
            writer.join(500)
            push.client.awaitTermination(Duration.ofMillis(500))
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    // Keep the final settlement and shutdown drops visible to the SDK's last metric collection.
    fun closeCallback() = metrics.callback.close()

    companion object {
        fun start(meter: Meter, resource: Resource, otlpToken: String?): CloudJfrProfiling {
            val labels = resource.profileLabels()
            val limits = JfrLimits()
            check(FlightRecorder.isAvailable())
            val push = PyroscopePush(otlpToken, limits)
            var stream: RecordingStream? = null
            var profiling: CloudJfrProfiling? = null
            try {
                stream = RecordingStream()
                profiling = CloudJfrProfiling(stream, push, labels, limits, meter)
                profiling.start()
                return profiling
            } catch (failure: Throwable) {
                runCatching { if (profiling != null) profiling.stopStream() else stream?.close() }
                runCatching { push.client.shutdownNow() }
                runCatching { profiling?.closeCallback() }
                throw failure
            }
        }
    }
}
