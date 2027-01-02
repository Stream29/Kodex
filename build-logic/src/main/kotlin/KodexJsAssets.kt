import org.gradle.api.DefaultTask
import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JsMainFunctionExecutionMode
import org.jetbrains.kotlin.gradle.dsl.JsModuleKind
import org.jetbrains.kotlin.gradle.dsl.JsSourceMapEmbedMode
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinJsBinaryMode
import org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrTarget
import org.jetbrains.kotlin.gradle.targets.js.webpack.KotlinWebpack
import org.jsoup.Jsoup

private const val MaxModifiedUtf8ChunkBytes: Int = 60 * 1024

const val WEB_BOOT_GUARD_SLOT_ANCHOR: String = "<!-- __KODEX_BOOT_GUARD_SLOT__ -->"

internal fun validateEmbeddedJsContent(script: String, label: String) {
    check(script.isNotEmpty()) { "Embedded JS '$label' must not be empty." }
    check('\u0000' !in script) { "Embedded JS '$label' contains forbidden NUL byte." }
    check('\r' !in script) { "Embedded JS '$label' contains forbidden CR (\\r) character." }
    val lower = script.lowercase()
    check("</script" !in lower) { "Embedded JS '$label' contains forbidden case-insensitive '</script' sequence." }
    check("<!--" !in script) { "Embedded JS '$label' contains forbidden '<!--' sequence." }
}

private fun modifiedUtf8ByteLength(ch: Char): Int {
    val code = ch.code
    return when {
        code in 0x0001..0x007F -> 1
        code == 0x0000 || code in 0x0080..0x07FF -> 2
        else -> 3
    }
}

private fun modifiedUtf8ByteLength(text: String): Int {
    var total = 0
    for (ch in text) {
        total += modifiedUtf8ByteLength(ch)
    }
    return total
}

private fun chunkByModifiedUtf8(text: String, maxBytesExclusive: Int = MaxModifiedUtf8ChunkBytes): List<String> {
    require(maxBytesExclusive > 6) { "Chunk byte bound must exceed one surrogate pair: $maxBytesExclusive" }
    val chunks = mutableListOf<String>()
    var start = 0
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        val chBytes = modifiedUtf8ByteLength(ch)
        val isHighSurrogate = ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()
        val stepChars = if (isHighSurrogate) 2 else 1
        val stepBytes = if (isHighSurrogate) chBytes + modifiedUtf8ByteLength(text[index + 1]) else chBytes
        if (bytes + stepBytes >= maxBytesExclusive && index > start) {
            chunks.add(text.substring(start, index))
            start = index
            bytes = 0
        }
        bytes += stepBytes
        index += stepChars
    }
    if (start < text.length || chunks.isEmpty()) {
        chunks.add(text.substring(start))
    }
    for ((idx, chunk) in chunks.withIndex()) {
        val chunkBytes = modifiedUtf8ByteLength(chunk)
        check(chunkBytes < maxBytesExclusive) {
            "Chunk $idx Modified UTF-8 size ($chunkBytes bytes) is not strictly < $maxBytesExclusive."
        }
    }
    check(chunks.joinToString("") == text) { "Chunked embedded JS does not reconstruct exact original text." }
    return chunks
}

private fun escapeKotlinStringLiteral(value: String): String = buildString(value.length + 16) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '$' -> append("\\$")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\b' -> append("\\b")
            else -> if (ch.code < 0x20 || ch.code == 0x7F || ch == '\u2028' || ch == '\u2029') {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}

/**
 * Verifies the single compiled JS/MJS artifact emitted by `compileProductionExecutableKotlinJs`
 * (rejecting missing/multiple scripts or `.map` leaks) and copies exact original bytes to [outputFile].
 */
@CacheableTask
abstract class VerifySingleJsScriptTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDirectory: DirectoryProperty

    @get:Input
    abstract val expectedExtension: Property<String>

    @get:Input
    abstract val outputFileName: Property<String>

    @get:Input
    abstract val validateForInline: Property<Boolean>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun verifyAndCopy() {
        val root = inputDirectory.get().asFile
        val allFiles = root.walkTopDown().filter { it.isFile }.toList()
        val mapFiles = allFiles.filter { it.name.endsWith(".map") }
        check(mapFiles.isEmpty()) {
            "Unexpected source map files in JS link output: ${mapFiles.map { it.relativeTo(root).path }}"
        }
        val scripts = allFiles.filter { it.name.endsWith(".js") || it.name.endsWith(".mjs") }
        check(scripts.size == 1) {
            "Expected exactly 1 compiled JS script in $root, found ${scripts.size}: ${scripts.map { it.relativeTo(root).path }}"
        }
        val script = scripts.single()
        val ext = expectedExtension.get()
        check(script.name.endsWith(ext)) {
            "Expected compiled JS script ending with '$ext', found '${script.name}'."
        }
        val bytes = script.readBytes()
        check(bytes.isNotEmpty()) { "Compiled JS script '${script.name}' is empty." }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        if (validateForInline.get()) {
            validateEmbeddedJsContent(text, outputFileName.get())
        }
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
    }
}

/**
 * Verifies the entire webpack output directory emitted for Preview Head contains strictly one expected
 * `.js` bundle (zero extra chunks/scripts, zero `.map` files, safe for inline embedding) and copies
 * exact original bytes to [outputFile].
 */
@CacheableTask
abstract class VerifySingleWebpackJsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDirectory: DirectoryProperty

    @get:Input
    abstract val outputFileName: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun verifyAndCopy() {
        val root = inputDirectory.get().asFile
        val expectedName = outputFileName.get()
        check(root.isDirectory) { "Missing webpack output directory: $root" }
        val allFiles = root.walkTopDown().filter { it.isFile }.toList()
        val mapFiles = allFiles.filter { it.name.endsWith(".map") }
        check(mapFiles.isEmpty()) {
            "Unexpected source map files in webpack output: ${mapFiles.map { it.relativeTo(root).invariantSeparatorsPath }.sorted()}"
        }
        val scripts = allFiles.filter { it.name.endsWith(".js") || it.name.endsWith(".mjs") || it.name.endsWith(".cjs") }
        check(scripts.size == 1) {
            "Expected exactly 1 webpack JS bundle in $root, found ${scripts.size}: ${scripts.map { it.relativeTo(root).invariantSeparatorsPath }.sorted()}"
        }
        val script = scripts.single()
        val relPath = script.relativeTo(root).invariantSeparatorsPath
        check(relPath == expectedName) {
            "Expected single webpack JS bundle '$expectedName' in $root, found '$relPath'."
        }
        val unexpectedFiles = allFiles.filter { it != script }
        check(unexpectedFiles.isEmpty()) {
            "Unexpected extra files in webpack output directory $root: ${unexpectedFiles.map { it.relativeTo(root).invariantSeparatorsPath }.sorted()}"
        }
        val bytes = script.readBytes()
        check(bytes.isNotEmpty()) { "Webpack JS output '$relPath' is empty." }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        validateEmbeddedJsContent(text, expectedName)
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
    }
}

/**
 * Generates an `internal` Kotlin source file under `build/generated` containing a verified JS artifact
 * split into `< 60 KiB` Modified UTF-8 string chunks concatenated at runtime (reconstructing exact bytes).
 */
@CacheableTask
abstract class GenerateEmbeddedJsSourceTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val scriptFile: RegularFileProperty

    @get:Input
    abstract val packageName: Property<String>

    @get:Input
    abstract val propertyName: Property<String>

    @get:Input
    abstract val mode: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val scriptMode = mode.get()
        check(scriptMode in setOf("inline-html-script", "embedded-script")) {
            "Unsupported GenerateEmbeddedJsSourceTask mode: '$scriptMode'"
        }
        val sourceFile = scriptFile.get().asFile
        val bytes = sourceFile.readBytes()
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        validateEmbeddedJsContent(text, "${propertyName.get()} ($scriptMode)")
        val chunks = chunkByModifiedUtf8(text)
        val out = buildString {
            append("package ").append(packageName.get()).append("\n\n")
            chunks.forEachIndexed { idx, chunk ->
                append("private val ").append(propertyName.get()).append("Chunk").append(idx)
                    .append(": String = ").append(escapeKotlinStringLiteral(chunk)).append('\n')
            }
            append("\ninternal val ").append(propertyName.get()).append(": String = buildString(")
                .append(text.length).append(") {\n")
            chunks.indices.forEach { idx ->
                append("    append(").append(propertyName.get()).append("Chunk").append(idx).append(")\n")
            }
            append("}\n")
        }
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(out, Charsets.UTF_8)
        }
    }
}

/**
 * Injects a verified compiled classic Boot script verbatim into an HTML template at a single
 * exact [slotAnchor] comment marker, enforcing U1 inline safety and exact script-body readback.
 */
@CacheableTask
abstract class InjectInlineBootScriptTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val templateFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bootScriptFile: RegularFileProperty

    @get:Input
    abstract val slotAnchor: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun inject() {
        val anchor = slotAnchor.get()
        check(anchor.isNotEmpty()) { "Boot slot anchor must not be empty." }
        val templateText = templateFile.get().asFile.readBytes().decodeToString(throwOnInvalidSequence = true)
        val first = templateText.indexOf(anchor)
        check(first >= 0) { "Missing required Boot slot anchor '$anchor' in ${templateFile.get().asFile}" }
        check(templateText.indexOf(anchor, first + anchor.length) < 0) {
            "Duplicate Boot slot anchor '$anchor' in ${templateFile.get().asFile}"
        }
        val scriptBytes = bootScriptFile.get().asFile.readBytes()
        val scriptText = scriptBytes.decodeToString(throwOnInvalidSequence = true)
        validateEmbeddedJsContent(scriptText, "browser-boot (inline-html-script)")
        val openTag = "<script id=\"kodex-boot-guard\">"
        val closeTag = "</script>"
        val injectedBlock = openTag + scriptText + closeTag
        val rendered = templateText.substring(0, first) + injectedBlock + templateText.substring(first + anchor.length)
        check(anchor !in rendered) { "Unreplaced Boot slot anchor '$anchor' remained after injection." }
        val openIdx = rendered.indexOf(openTag)
        check(openIdx == first) { "Boot guard script tag offset mismatch after injection." }
        val closeIdx = rendered.indexOf(closeTag, openIdx + openTag.length)
        check(closeIdx > openIdx) { "Unterminated Boot guard script tag after injection." }
        val rawReadbackBytes = rendered.substring(openIdx + openTag.length, closeIdx).toByteArray(Charsets.UTF_8)
        check(rawReadbackBytes.contentEquals(scriptBytes)) {
            "Inline Boot script raw readback byte mismatch (expected ${scriptBytes.size} bytes, got ${rawReadbackBytes.size} bytes)."
        }
        val parsedScripts = Jsoup.parse(rendered).select("script#kodex-boot-guard")
        check(parsedScripts.size == 1) {
            "Expected exactly 1 HTML5 <script id=\"kodex-boot-guard\"> element, found ${parsedScripts.size}."
        }
        val html5ReadbackBytes = parsedScripts.single().data().toByteArray(Charsets.UTF_8)
        check(html5ReadbackBytes.contentEquals(scriptBytes)) {
            "Inline Boot script HTML5 readback byte mismatch (expected ${scriptBytes.size} bytes, got ${html5ReadbackBytes.size} bytes)."
        }
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(rendered, Charsets.UTF_8)
        }
    }
}

fun Project.registerAssetConsumer(
    configurationName: String,
    producerProjectPath: String,
    producerElementsConfiguration: String,
): NamedDomainObjectProvider<Configuration> {
    val config = configurations.register(configurationName) {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }
    dependencies.add(
        configurationName,
        dependencies.project(mapOf("path" to producerProjectPath, "configuration" to producerElementsConfiguration)),
    )
    return config
}

fun Project.configureKodexJsExecutable(
    moduleKind: JsModuleKind,
    outputFileName: String,
    elementsConfigurationName: String,
    useProductionWebpack: Boolean = false,
    validateForInline: Boolean = false,
) {
    val targetFileName = outputFileName
    val kmp = extensions.getByType(KotlinMultiplatformExtension::class.java)
    val jsTarget = kmp.targets.getByName("js") as KotlinJsIrTarget
    jsTarget.compilerOptions {
        target.set("es2015")
        this.moduleKind.set(moduleKind)
    }
    jsTarget.browser {
        testTask { enabled = false }
        runTask { enabled = false }
        if (useProductionWebpack) {
            commonWebpackConfig {
                sourceMaps = false
                devtool = null
                this.outputFileName = targetFileName
                output?.library = null
                output?.libraryTarget = null
            }
            webpackTask {
                sourceMaps = false
                output.library = null
                output.libraryTarget = null
                mainOutputFileName.set(targetFileName)
            }
        } else {
            webpackTask { enabled = false }
        }
    }
    val prodBinary = jsTarget.binaries.executable().single { it.mode == KotlinJsBinaryMode.PRODUCTION }
    prodBinary.linkTask.configure {
        compilerOptions {
            main.set(JsMainFunctionExecutionMode.CALL)
            sourceMap.set(false)
            sourceMapEmbedSources.convention(null as JsSourceMapEmbedMode?)
            sourceMapEmbedSources.set(null as JsSourceMapEmbedMode?)
        }
    }
    val disabledNames = buildList {
        add("jsBrowserDevelopmentWebpack")
        add("jsBrowserDevelopmentRun")
        add("jsBrowserProductionRun")
        add("jsBrowserDevelopmentExecutableDistribution")
        add("jsBrowserDistribution")
        add("jsBrowserProductionExecutableDistribution")
        if (!useProductionWebpack) add("jsBrowserProductionWebpack")
    }
    disabledNames.forEach { taskName ->
        tasks.matching { it.name == taskName }.configureEach { enabled = false }
    }

    val verifiedFileProvider = if (useProductionWebpack) {
        val webpackTask = tasks.named("jsBrowserProductionWebpack", KotlinWebpack::class.java)
        val verifyTask = tasks.register("verifyProductionJsBundle", VerifySingleWebpackJsTask::class.java) {
            inputDirectory.set(webpackTask.flatMap { it.outputDirectory })
            this.outputFileName.set(targetFileName)
            outputFile.set(layout.buildDirectory.file("verified-js/$targetFileName"))
        }
        verifyTask.flatMap { it.outputFile }
    } else {
        val expectedExt = if (moduleKind == JsModuleKind.MODULE_ES) ".mjs" else ".js"
        val verifyTask = tasks.register("verifyProductionJsScript", VerifySingleJsScriptTask::class.java) {
            inputDirectory.set(prodBinary.linkTask.flatMap { it.destinationDirectory })
            this.expectedExtension.set(expectedExt)
            this.outputFileName.set(targetFileName)
            this.validateForInline.set(validateForInline)
            outputFile.set(layout.buildDirectory.file("verified-js/$targetFileName"))
        }
        verifyTask.flatMap { it.outputFile }
    }

    configurations.create(elementsConfigurationName) {
        isCanBeConsumed = true
        isCanBeResolved = false
        isTransitive = false
        outgoing.artifact(verifiedFileProvider)
    }
}
