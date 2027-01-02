package io.github.stream29.kodex.ops
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val actions: Map<String, (Map<String, List<String>>) -> Unit> = mapOf(
    "verify" to ::verifyRelease, "image" to ::publishImage, "github" to ::publishGithub, "oss" to ::publishOss,
    "apply" to ::applyStep, "sql" to ::sqlStep, "verify-db" to ::verifyDbStep,
)
internal fun cleanEnv(vararg keep: String, extra: Map<String, String> = emptyMap()): Map<String, String> = buildMap {
    for (k in listOf("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL") + keep) System.getenv(k)?.let { put(k, it) }
    putAll(extra)
}
internal fun exec(argv: List<String>, timeoutSec: Long = 300, env: Map<String, String> = cleanEnv(), dir: Path? = null, checkExit: Boolean = true): Triple<Int, String, String> {
    val p = ProcessBuilder(argv).apply { dir?.let { directory(it.toFile()) } }.also { it.environment().apply { clear() }.putAll(env) }.start()
    var out = ""
    var err = ""
    val t1 = Thread.ofVirtual().start { out = p.inputStream.readAllBytes().decodeToString() }
    val t2 = Thread.ofVirtual().start { err = p.errorStream.readAllBytes().decodeToString() }
    if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
        p.destroyForcibly()
        error("Timed out (${timeoutSec}s): ${argv.first()}")
    }
    t1.join(5_000)
    t2.join(5_000)
    if (checkExit) check(p.exitValue() == 0) { "Exit ${p.exitValue()} for ${argv.first()}: ${err.ifBlank { out }}" }
    return Triple(p.exitValue(), out, err)
}
public fun main(args: Array<String>): Unit = (args.firstOrNull()?.let(actions::get) ?: error("Actions: ${actions.keys.joinToString("|")}"))(parseOpts(args.drop(1)))
