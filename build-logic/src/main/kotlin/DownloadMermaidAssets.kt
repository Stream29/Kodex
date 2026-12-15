import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

data class MermaidPackage(
    @get:Input val name: String,
    @get:Input val version: String,
    @get:Input val archiveSha256: String,
    @get:Input val script: String,
    @get:Input val scriptSha256: String,
    @get:Input val licenseSha256: String,
) {
    @get:Input val noticePath: String get() = "third-party/mermaid/$name-LICENSE.txt"
}

@CacheableTask
abstract class DownloadMermaidAssets : DefaultTask() {
    companion object {
        const val Engine = "kodex-mermaid.js"
        const val DevMetadata = "kodex-mermaid.dev.json"
        const val EngineBytes = 2_780_292
        const val EngineSha256 = "2414f23911f25527109f3a0282b9c2fa0704a909d99048fcd5e830ea19f4c430"
        val Packages = listOf(
            MermaidPackage(
                "mermaid", "11.12.0",
                "93492e4d609be83653a41c435f4cbd7e74419f7fa6b4fc90a8c983195f64af82",
                "package/dist/mermaid.min.js",
                "07e37dfa97b337ccc85365d57eddf99b9706f09db3b59b260d0333b23b343c4b",
                "ec9fb67dcb25eccc416ed56e1aab819222c805a2a4bfe4cb19e7556bf2ffde80",
            ),
            MermaidPackage(
                "dompurify", "3.5.1",
                "a13c474a366d6541480de303d81602ee7c5c2f1f4f343e8ccb0cc004a4e9e7ca",
                "package/dist/purify.min.js",
                "a13be6d8a4a810f42894a3112b219d642e403146100afee22d923a0ae9476d64",
                "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
            ),
        )
    }

    @get:Nested val sources get() = Packages
    @get:Input val separator get() = "\n;\n"
    @get:Input val terminator get() = "\n"
    @get:Input val engineSha256 get() = EngineSha256
    @get:Input val engineBytes get() = EngineBytes

    @get:OutputDirectory abstract val destination: DirectoryProperty
    @get:Inject abstract val archives: ArchiveOperations

    private fun verify(name: String, bytes: ByteArray, expected: String) {
        val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        check(actual == expected) { "Unexpected SHA-256 for $name: $actual (expected $expected)" }
    }

    private fun download(pkg: MermaidPackage): Map<String, ByteArray> {
        val name = "${pkg.name}-${pkg.version}.tgz"
        val archive = temporaryDir.resolve(name)
        val expected = mapOf(pkg.script to pkg.scriptSha256, "package/LICENSE" to pkg.licenseSha256)
        val members = mutableMapOf<String, ByteArray>()
        try {
            val bytes = URI("https://registry.npmjs.org/${pkg.name}/-/$name").toURL().openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 30_000
            }.getInputStream().use { it.readBytes() }
            verify(name, bytes, pkg.archiveSha256)
            archive.writeBytes(bytes)
            archives.tarTree(archives.gzip(archive)).visit {
                val digest = expected[path] ?: return@visit
                check(!isDirectory && path !in members) { "Invalid or duplicate $path in $name" }
                val content = open().use { it.readBytes() }
                verify("$name:$path", content, digest)
                members[path] = content
            }
            check(members.keys == expected.keys) { "Missing ${expected.keys - members.keys} in $name" }
            return members
        } finally {
            archive.delete()
        }
    }

    @TaskAction
    fun prepare() {
        val entries = sources.associateWith(::download)
        val engine = java.io.ByteArrayOutputStream(engineBytes).apply {
            sources.forEachIndexed { index, pkg ->
                if (index > 0) write(separator.toByteArray())
                write(entries.getValue(pkg).getValue(pkg.script))
            }
            write(terminator.toByteArray())
        }.toByteArray()
        check(engine.size == engineBytes) { "Unexpected $Engine size: ${engine.size}" }
        verify(Engine, engine, engineSha256)
        check("./chunks/" !in engine.decodeToString()) { "$Engine must be a standalone classic script" }

        val root = destination.get().asFile.apply { mkdirs() }
        root.resolve(Engine).writeBytes(engine)
        root.resolve(DevMetadata).writeText("""{"sha256":"$engineSha256","bytes":$engineBytes}""" + "\n")
        for ((pkg, files) in entries) {
            root.resolve(pkg.noticePath).apply {
                parentFile.mkdirs()
                writeBytes(files.getValue("package/LICENSE"))
            }
        }
    }
}
