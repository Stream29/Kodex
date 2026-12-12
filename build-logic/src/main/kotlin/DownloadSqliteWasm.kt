import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

@CacheableTask
abstract class DownloadSqliteWasm : DefaultTask() {
    @get:Input
    abstract val version: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputFile
    abstract val archive: RegularFileProperty

    @TaskAction
    fun download() {
        val url = URI("https://registry.npmjs.org/@sqlite.org/sqlite-wasm/-/sqlite-wasm-${version.get()}.tgz").toURL()
        val bytes = url.openConnection().apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }.getInputStream().use { it.readBytes() }
        check(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) == sha256.get()) {
            "Unexpected @sqlite.org/sqlite-wasm archive SHA-256"
        }
        archive.get().asFile.apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
    }
}
