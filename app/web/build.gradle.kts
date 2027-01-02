@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import javax.imageio.ImageIO
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinUsages
import org.jetbrains.kotlin.gradle.targets.js.KotlinWasmTargetAttribute
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinWasmTargetDsl
import org.jsoup.Jsoup

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-web-executable")
    alias(libs.plugins.compose.multiplatform)
}

val sqliteWebAssets = configurations.create("sqliteWebAssets") {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    add(sqliteWebAssets.name, project(path = ":utils-sqlite", configuration = "sqliteWebAssetsElements"))
}

val browserBootAssets = registerAssetConsumer("browserBootAssets", ":app-browser-boot", "browserBootAssetsElements")
val browserGateAssets = registerAssetConsumer("browserGateAssets", ":app-web-gate", "browserGateAssetsElements")
val browserWorkerAssets = registerAssetConsumer("browserWorkerAssets", ":app-web-worker", "browserWorkerAssetsElements")
val previewHeadAssets = registerAssetConsumer("previewHeadAssets", ":app-web-preview-head", "previewHeadAssetsElements")

val prepareMermaidAssets = tasks.register<DownloadMermaidAssets>("prepareMermaidAssets") {
    destination.set(layout.buildDirectory.dir("generated/web-mermaid"))
}

kotlin {
    wasmJs {
        browser {
            commonWebpackConfig { outputFileName = "kodex-web.js" }
        }
    }
    sourceSets {
        wasmJsMain {
            resources.exclude("index.html", "browser-auth.js", "sw.js")
            resources.srcDir(sqliteWebAssets)
            resources.srcDir(prepareMermaidAssets.flatMap { it.destination })
            dependencies {
                implementation(project(":utils-browser"))
                implementation(project(":utils-local-storage"))
            }
        }
        commonMain.dependencies {
            implementation(project(":frontend-component-application-viewmodel"))
            implementation(project(":frontend-rpc"))
            implementation(project(":rpc-protocol"))
            implementation(project(":rpc-browser-client"))
            implementation(project(":utils-image-inspection"))
            implementation(libs.kotlincrypto.sha2)
            implementation(project(":app-web-renderer"))
            implementation(project(":frontend-component-widgets"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }
    }
}

val releaseVersion = kodexReleaseVersion
val generateWebVersion = tasks.register<GenerateKodexVersion>("generateWebVersion") {
    applicationVersion.set(releaseVersion)
    packageName.set("io.github.stream29.kodex.app.web")
    outputFile.set(layout.buildDirectory.file("generated/version/WebVersion.kt"))
}
val generateEmbeddedPreviewHeadScript = tasks.register<GenerateEmbeddedJsSourceTask>("generateEmbeddedPreviewHeadScript") {
    scriptFile.set(layout.file(previewHeadAssets.flatMap { it.elements }.map { files -> files.single().asFile }))
    packageName.set("io.github.stream29.kodex.app.web")
    propertyName.set("EmbeddedPreviewHeadScript")
    mode.set("inline-html-script")
    outputFile.set(layout.buildDirectory.file("generated/preview-head/EmbeddedPreviewHeadScript.kt"))
}
kotlin.sourceSets.named("wasmJsMain") {
    kotlin.srcDir(generateWebVersion.map { it.outputFile.get().asFile.parentFile })
    kotlin.srcDir(generateEmbeddedPreviewHeadScript.map { it.outputFile.get().asFile.parentFile })
}

val injectWebBootTemplate = tasks.register<InjectInlineBootScriptTask>("injectWebBootTemplate") {
    templateFile.set(layout.projectDirectory.file("src/wasmJsMain/resources/index.html"))
    bootScriptFile.set(layout.file(browserBootAssets.flatMap { it.elements }.map { files -> files.single().asFile }))
    slotAnchor.set(WEB_BOOT_GUARD_SLOT_ANCHOR)
    outputFile.set(layout.buildDirectory.file("generated/web-boot-template/index.html"))
}

tasks.named<Copy>("wasmJsProcessResources") {
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from(injectWebBootTemplate.flatMap { it.outputFile })
    from(browserGateAssets) {
        rename { "browser-auth.js" }
    }
}

val webVersion = tasks.register("webVersion") {
    val directory = layout.buildDirectory.dir("generated/web-version")
    val applicationVersion = releaseVersion
    inputs.property("applicationVersion", applicationVersion)
    outputs.dir(directory)
    doLast {
        directory.get().asFile.apply { mkdirs() }.resolve("version.txt").writeText("${applicationVersion.get()}\n")
    }
}
kotlin.sourceSets.named("wasmJsMain") { resources.srcDir(webVersion) }

val composeUiVersion = resolveComposeUiWasmVersion()
val composeUiNotices = configurations.create("composeUiNotices") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
val composeUiTextVersion = resolveComposeUiTextWasmVersion()
val composeUiTextNotices = configurations.create("composeUiTextNotices") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    composeUiNotices("org.jetbrains.compose.ui:ui-wasm-js:$composeUiVersion:sources@jar")
    if (isKodexComposeUiTextForkVersion(composeUiTextVersion)) {
        composeUiTextNotices("org.jetbrains.compose.ui:ui-text-wasm-js:$composeUiTextVersion:sources@jar")
    }
}

val katexFontResources = configurations.create("katexFontResources") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, KotlinUsages.KOTLIN_RESOURCES_JS))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, KotlinUsages.KOTLIN_RESOURCES_JS))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.wasm)
        attribute(KotlinWasmTargetAttribute.wasmTargetAttribute, KotlinWasmTargetAttribute.js)
    }
}
dependencies {
    katexFontResources(libs.latex.fonts.katex)
}

@CacheableTask
abstract class SyncComposeNotices : DefaultTask() {
    @get:Classpath
    abstract val uiSourceArchives: ConfigurableFileCollection

    @get:Classpath
    abstract val uiTextSourceArchives: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @get:Inject
    abstract val archives: ArchiveOperations

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun syncNotices() {
        check(!uiSourceArchives.isEmpty) {
            "Missing patched ui-wasm-js sources archive for third-party/compose-ui notices."
        }
        check(!uiTextSourceArchives.isEmpty) {
            "Missing patched ui-text-wasm-js sources archive for third-party/compose-ui-text notices. " +
                "Pass -P$KODEX_COMPOSE_UI_TEXT_STAGING_REPO_PROPERTY=<dir> " +
                "-P$KODEX_COMPOSE_UI_TEXT_VERSION_PROPERTY=1.11.1-kodex.<12hex> until published."
        }
        files.sync {
            from(uiSourceArchives.files.map { archives.zipTree(it) }) {
                include(
                    "META-INF/androidx/compose/ui/ui/LICENSE.txt",
                    "META-INF/androidx/compose/ui/ui/KODEX-NOTICE.md",
                )
                eachFile {
                    path = "third-party/compose-ui/" + if (name == "KODEX-NOTICE.md") "NOTICE.md" else name
                }
                includeEmptyDirs = false
            }
            from(uiTextSourceArchives.files.map { archives.zipTree(it) }) {
                include(
                    "META-INF/androidx/compose/ui/ui-text/LICENSE.txt",
                    "META-INF/androidx/compose/ui/ui-text/KODEX-NOTICE.md",
                )
                eachFile {
                    path = "third-party/compose-ui-text/" + if (name == "KODEX-NOTICE.md") "NOTICE.md" else name
                }
                includeEmptyDirs = false
            }
            into(destination)
        }
        val out = destination.get().asFile
        for (rel in listOf(
            "third-party/compose-ui/LICENSE.txt",
            "third-party/compose-ui/NOTICE.md",
            "third-party/compose-ui-text/LICENSE.txt",
            "third-party/compose-ui-text/NOTICE.md",
        )) {
            val file = out.resolve(rel)
            check(file.isFile && file.length() > 0L) {
                "Expected non-empty Compose notice file after sync: $rel"
            }
        }
    }
}

val webCompatibilityNotices = tasks.register<SyncComposeNotices>("webCompatibilityNotices") {
    uiSourceArchives.from(composeUiNotices)
    uiTextSourceArchives.from(composeUiTextNotices)
    destination.set(layout.buildDirectory.dir("generated/web-third-party"))
}
kotlin.sourceSets.named("wasmJsMain") { resources.srcDir(webCompatibilityNotices) }

// The renderer's latex-fonts-katex Wasm dependency contributes the actual fonts via
// Compose's dependency-resource collection, at the same paths used by the font loader.
val webLatexNotices = tasks.register<Sync>("webLatexNotices") {
    into(layout.buildDirectory.dir("generated/web-latex-notices"))
    into("third-party/latex") {
        from(layout.projectDirectory.dir("licenses/latex"))
    }
}
kotlin.sourceSets.named("wasmJsMain") { resources.srcDir(webLatexNotices) }

@CacheableTask
abstract class SyncKatexFonts : DefaultTask() {
    @get:Classpath
    abstract val sourceArchives: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @get:Inject
    abstract val archives: ArchiveOperations

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun syncFonts() {
        files.sync {
            from(sourceArchives.files.map { archives.zipTree(it) }) {
                include("composeResources/com.hrm.latex.fonts.katex.resources/font/*.ttf")
                eachFile { path = name }
                includeEmptyDirs = false
            }
            into(destination)
        }
    }
}

val syncKatexFonts = tasks.register<SyncKatexFonts>("syncKatexFonts") {
    sourceArchives.from(katexFontResources)
    destination.set(layout.buildDirectory.dir("generated/katex-fonts"))
}

object WebShellBuildSupport {
    class InstallAsset(val size: Int? = null, val rel: String? = null, val purpose: String? = null) {
        val role = if (size == null) "web-manifest" else "install-icon"
        val mime = if (size == null) "application/manifest+json" else "image/png"
        val sizes = size?.let { "${it}x$it" }.orEmpty()
    }

    val InstallAssets = mapOf(
        "manifest.webmanifest" to InstallAsset(rel = "manifest"),
        "icon-192.png" to InstallAsset(192, purpose = "any"),
        "icon-512.png" to InstallAsset(512, purpose = "any"),
        "icon-maskable-512.png" to InstallAsset(512, purpose = "maskable"),
        "apple-touch-icon.png" to InstallAsset(180, rel = "apple-touch-icon"),
        "favicon-32.png" to InstallAsset(32, rel = "icon"),
    )

    fun checkInstallAssets(root: File, html: String, assets: List<WebAssetRecord>) {
        val head = Jsoup.parse(html).head()
        val manifestPath = InstallAssets.entries.single { it.value.size == null }.key
        val manifest = asObject(parseJson(root.resolve(manifestPath).readText()), manifestPath)
        val icons = asArray(manifest["icons"], "manifest.icons").map { asObject(it, "manifest icon") }
        check(icons.size == InstallAssets.values.count { it.purpose != null }) { "Unexpected manifest icon count" }
        for ((path, spec) in InstallAssets) {
            val record = assets.singleOrNull { it.path == path }
            check(record != null && record.policy == "entry" && record.url == path &&
                record.role == spec.role && record.mime == spec.mime) { "Missing or invalid install entry: $path" }
            if (spec.rel != null) {
                val link = head.select("link[rel=${spec.rel}]").singleOrNull()
                check(link != null && link.attr("href") == "./$path" && link.attr("type") == spec.mime &&
                    link.attr("sizes") == spec.sizes) { "Invalid ${spec.rel} link for $path" }
            } else {
                val icon = icons.singleOrNull { it["src"] == "./$path" }
                check(icon != null && icon["purpose"] == spec.purpose && icon["type"] == spec.mime &&
                    icon["sizes"] == spec.sizes) { "Invalid manifest icon: $path" }
            }
            if (spec.size == null) continue
            ImageIO.createImageInputStream(root.resolve(path)).use { input ->
                val reader = ImageIO.getImageReadersByFormatName("PNG").next()
                try {
                    reader.input = input
                    val image = reader.read(0)
                    check(image.width == spec.size && image.height == spec.size) { "Expected ${spec.sizes} PNG: $path" }
                } finally {
                    reader.dispose()
                }
            }
        }
    }

    const val ManifestSchemaVersion: Int = 1
    const val RendererVersion: String = "2"
    const val FontFingerprintAlgorithmVersion: String = "sha256-v1"
    const val ThemeFontPrefix: String = "composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/"
    const val KatexFontPrefix: String = "composeResources/com.hrm.latex.fonts.katex.resources/font/"

    val SqliteFileNames: List<String> = listOf(
        "kodex-sqlite-runtime.js",
        "kodex-sqlite.worker.js",
        "sqlite3.wasm",
    )

    val SqliteRoleByFileName: Map<String, String> = mapOf(
        "kodex-sqlite-runtime.js" to "sqlite-runtime",
        "kodex-sqlite.worker.js" to "sqlite-worker",
        "sqlite3.wasm" to "sqlite-wasm",
    )

    val ThemeFontRoleByPath: Map<String, String> = mapOf(
        "${ThemeFontPrefix}noto_sans_sc.ttf" to "startup-font-sc",
        "${ThemeFontPrefix}jetbrains_mono_regular.ttf" to "startup-font-mono-regular",
        "${ThemeFontPrefix}jetbrains_mono_bold.ttf" to "startup-font-mono-bold",
        "${ThemeFontPrefix}noto_sans_math.ttf" to "math-font",
        "${ThemeFontPrefix}noto_sans_symbols.ttf" to "symbols-font",
        "${ThemeFontPrefix}noto_sans_symbols_2.ttf" to "symbols-2-font",
        "${ThemeFontPrefix}noto_emoji.ttf" to "emoji-font",
    )

    val ExpectedNoticePaths: Set<String> = setOf(
        "composeResources/io.github.stream29.kodex.app.ui.browser.resources/files/fonts/OFL-NotoFonts.txt",
        "composeResources/io.github.stream29.kodex.app.ui.browser.resources/files/fonts/SOURCE.md",
        "third-party/compose-ui/LICENSE.txt",
        "third-party/compose-ui/NOTICE.md",
        "third-party/compose-ui-text/LICENSE.txt",
        "third-party/compose-ui-text/NOTICE.md",
        "third-party/latex/LICENSE",
        "third-party/latex/THIRD_PARTY_NOTICES.md",
        "third-party/markdown/NOTICE.md",
    ) + DownloadMermaidAssets.Packages.map { it.noticePath }

    val UniqueRoles: Set<String> = setOf(
        "app-license",
        "app-script",
        "app-source-map",
        "app-wasm",
        "gate-script",
        "gate-style",
        "mermaid-engine",
        "service-worker",
        "skiko-wasm",
        "sqlite-runtime",
        "sqlite-wasm",
        "sqlite-worker",
        "version-text",
    ) + ThemeFontRoleByPath.values

    data class FontFingerprint(
        val path: String,
        val sha256: String,
        val bytes: Long,
    )

    data class WasmRoleRecord(
        val role: String,
        val path: String,
        val sha256: String,
        val bytes: Long,
        val sourceFilename: String,
    )

    data class WebAssetRecord(
        val role: String,
        val path: String,
        val url: String,
        val sha256: String,
        val bytes: Long,
        val mime: String,
        val policy: String,
    )

    data class WebShellModel(
        val schema: Int,
        val rendererVersion: String,
        val protocol: String,
        val assets: List<WebAssetRecord>,
        val templateHash: String,
        val workerHash: String,
    )

    fun sha256Bytes(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(sha256Bytes(bytes))

    fun sriSha256(bytes: ByteArray): String = "sha256-${Base64.getEncoder().encodeToString(sha256Bytes(bytes))}"

    fun compareUtf8(left: String, right: String): Int {
        val a = left.toByteArray(Charsets.UTF_8)
        val b = right.toByteArray(Charsets.UTF_8)
        val minLen = minOf(a.size, b.size)
        for (index in 0 until minLen) {
            val diff = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    val assetComparator: Comparator<WebAssetRecord> = Comparator { a, b ->
        val roleCmp = compareUtf8(a.role, b.role)
        if (roleCmp != 0) roleCmp else compareUtf8(a.path, b.path)
    }

    fun validateRelativePath(path: String) {
        check(path.isNotEmpty() && !path.startsWith("/") && !path.endsWith("/")) {
            "Invalid relative asset path: '$path'"
        }
        check('\\' !in path && '?' !in path && '#' !in path) {
            "Unsafe character in asset path: '$path'"
        }
        val segments = path.split('/')
        check(segments.none { it.isEmpty() || it == "." || it == ".." }) {
            "Out-of-bounds segment in asset path: '$path'"
        }
    }

    fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    fun escapeForHtmlScript(json: String): String = buildString(json.length) {
        for (ch in json) {
            when (ch) {
                '<' -> append("\\u003c")
                '>' -> append("\\u003e")
                '&' -> append("\\u0026")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> append(ch)
            }
        }
    }

    fun encodeCanonicalModel(model: WebShellModel): String = buildString {
        append('{')
        append("\"schema\":").append(model.schema)
        append(",\"rendererVersion\":").append(jsonString(model.rendererVersion))
        append(",\"protocol\":").append(jsonString(model.protocol))
        append(",\"assets\":[")
        model.assets.forEachIndexed { index, asset ->
            if (index > 0) append(',')
            append('{')
            append("\"role\":").append(jsonString(asset.role))
            append(",\"path\":").append(jsonString(asset.path))
            append(",\"url\":").append(jsonString(asset.url))
            append(",\"sha256\":").append(jsonString(asset.sha256))
            append(",\"bytes\":").append(asset.bytes)
            append(",\"mime\":").append(jsonString(asset.mime))
            append(",\"policy\":").append(jsonString(asset.policy))
            append('}')
        }
        append(']')
        append(",\"templateHash\":").append(jsonString(model.templateHash))
        append(",\"workerHash\":").append(jsonString(model.workerHash))
        append('}')
    }

    fun encodeEmbeddedManifest(release: String, canonicalModelJson: String): String =
        "{\"release\":${jsonString(release)},\"model\":$canonicalModelJson}"

    fun encodeManifestFile(release: String, canonicalModelJson: String, indexSha256: String): String =
        "{\"release\":${jsonString(release)},\"model\":$canonicalModelJson,\"indexSha256\":${jsonString(indexSha256)}}\n"

    fun encodeFontFingerprints(algorithmVersion: String, entries: List<FontFingerprint>): String = buildString {
        append('{')
        append("\"algorithmVersion\":").append(jsonString(algorithmVersion))
        append(",\"fonts\":[")
        entries.forEachIndexed { index, entry ->
            if (index > 0) append(',')
            append('{')
            append("\"path\":").append(jsonString(entry.path))
            append(",\"sha256\":").append(jsonString(entry.sha256))
            append(",\"bytes\":").append(entry.bytes)
            append('}')
        }
        append("]}\n")
    }

    fun replaceExactOnce(source: String, target: String, replacement: String, label: String): String {
        val first = source.indexOf(target)
        check(first >= 0) { "Missing required template anchor for $label: $target" }
        val second = source.indexOf(target, first + target.length)
        check(second < 0) { "Duplicate template anchor for $label: $target" }
        return source.substring(0, first) + replacement + source.substring(first + target.length)
    }

    fun noticeMimeFor(path: String): String = when {
        path.endsWith(".md") -> "text/markdown"
        else -> "text/plain"
    }

    fun checkMermaidDistribution(
        html: String,
        byRole: Map<String, List<WebAssetRecord>>,
        root: File,
        prepared: File,
        webpackMetadata: File,
    ) {
        val engine = byRole.getValue("mermaid-engine").single()
        check(engine.path == DownloadMermaidAssets.Engine && engine.url == "${engine.path}?h=${engine.sha256}" &&
            engine.sha256 == DownloadMermaidAssets.EngineSha256 && engine.bytes == DownloadMermaidAssets.EngineBytes.toLong() &&
            engine.mime == "text/javascript" && engine.policy == "immutable-sw-startup") {
            "Invalid Mermaid startup asset: $engine"
        }
        val notices = byRole.getValue("third-party-notice").associateBy { it.path }
        check(notices.keys == ExpectedNoticePaths) { "Unexpected third-party notice paths: ${notices.keys}" }
        for (pkg in DownloadMermaidAssets.Packages) {
            val notice = notices.getValue(pkg.noticePath)
            check(notice.mime == "text/plain" && notice.policy == "entry" && notice.sha256 == pkg.licenseSha256 &&
                root.resolve(notice.path).readBytes().contentEquals(prepared.resolve(notice.path).readBytes())) {
                "Incorrect packaged ${pkg.name} license"
            }
        }
        val doc = Jsoup.parse(html, "https://kodex.invalid/")
        check(doc.selectFirst("html")?.attr("data-asset-mode") == "production" &&
            doc.select("[data-asset-mode=development]").isEmpty()) { "Development asset mode leaked into production" }
        for (element in doc.select("script[src], link[href]")) {
            val target = when {
                element.normalName() == "link" && element.attr("rel").split(Regex("\\s+")).any { it.equals("modulepreload", true) } ->
                    element.absUrl("href")
                element.normalName() == "script" && element.attr("type").trim().lowercase() in
                    setOf("", "module", "text/javascript", "application/javascript", "application/ecmascript", "text/ecmascript") ->
                    element.absUrl("src")
                else -> continue
            }
            check(URI(target).path?.substringAfterLast('/') != engine.path) {
                "Mermaid must not be loaded by the startup HTML: $element"
            }
        }
        val metadata = asObject(parseJson(webpackMetadata.readText()), "webpack metadata")
        check(metadata["checkedBundleSha256"] == byRole.getValue("app-script").single().sha256) {
            "The application bundle differs from the Webpack graph checked for Mermaid imports"
        }
    }

    fun verifySqliteRelativeClosure(sqliteDir: File) {
        val actualFiles = sqliteDir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(sqliteDir).invariantSeparatorsPath }
            .sorted()
            .toList()
        check(actualFiles == SqliteFileNames.sorted()) {
            "Expected exact SQLite 3-file closure ${SqliteFileNames.sorted()} in $sqliteDir, found: $actualFiles"
        }
        val worker = sqliteDir.resolve("kodex-sqlite.worker.js").readText(Charsets.UTF_8)
        check(
            Regex("""\bimport\s+[A-Za-z_${'$'}][\w${'$'}]*\s+from\s*["']\./kodex-sqlite-runtime\.js["']""").containsMatchIn(worker),
        ) {
            "SQLite worker must default-import ./kodex-sqlite-runtime.js relatively"
        }
        check(
            !worker.contains("'/kodex-sqlite") && !worker.contains("\"/kodex-sqlite") &&
                !worker.contains("'/sqlite/") && !worker.contains("\"/sqlite/"),
        ) {
            "SQLite worker must not hardcode root-absolute SQLite URLs"
        }
        val runtime = sqliteDir.resolve("kodex-sqlite-runtime.js").readText(Charsets.UTF_8)
        check(runtime.contains("sqlite3.wasm") && runtime.contains("import.meta.url")) {
            "SQLite runtime must resolve sqlite3.wasm relative to import.meta.url"
        }
    }

    fun parseJson(text: String): Any? {
        val parser = SimpleJsonParser(text)
        val result = parser.parseValue()
        parser.skipWhitespace()
        check(parser.isAtEnd()) { "Trailing characters after JSON document" }
        return result
    }

    @Suppress("UNCHECKED_CAST")
    fun asObject(value: Any?, context: String): Map<String, Any?> =
        value as? Map<String, Any?> ?: error("Expected JSON object for $context")

    @Suppress("UNCHECKED_CAST")
    fun asArray(value: Any?, context: String): List<Any?> =
        value as? List<Any?> ?: error("Expected JSON array for $context")

    fun asString(value: Any?, context: String): String =
        value as? String ?: error("Expected JSON string for $context")

    fun asLong(value: Any?, context: String): Long =
        (value as? Number)?.toLong() ?: error("Expected JSON number for $context")

    fun asInt(value: Any?, context: String): Int =
        (value as? Number)?.toInt() ?: error("Expected JSON integer for $context")

    fun parseFontFingerprints(file: File): Map<String, FontFingerprint> {
        val root = asObject(parseJson(file.readText(Charsets.UTF_8)), file.name)
        check(asString(root["algorithmVersion"], "algorithmVersion") == FontFingerprintAlgorithmVersion) {
            "Unexpected font fingerprint algorithmVersion in ${file.name}"
        }
        val result = linkedMapOf<String, FontFingerprint>()
        for (item in asArray(root["fonts"], "fonts")) {
            val obj = asObject(item, "font entry")
            val path = asString(obj["path"], "font.path")
            val sha256 = asString(obj["sha256"], "font.sha256")
            val bytes = asLong(obj["bytes"], "font.bytes")
            validateRelativePath(path)
            check(sha256.matches(Regex("^[0-9a-f]{64}$"))) { "Invalid font sha256 for $path" }
            check(bytes > 0L) { "Empty font entry for $path" }
            check(result.put(path, FontFingerprint(path, sha256, bytes)) == null) {
                "Duplicate font fingerprint entry for $path"
            }
        }
        return result
    }

    fun parseWasmRoles(file: File): Map<String, WasmRoleRecord> {
        val root = asObject(parseJson(file.readText(Charsets.UTF_8)), file.name)
        check(asInt(root["schema"], "wasm-roles.schema") == 1) {
            "Unsupported wasm-roles schema in ${file.name}"
        }
        val byPath = linkedMapOf<String, WasmRoleRecord>()
        val seenRoles = mutableSetOf<String>()
        for (item in asArray(root["assets"], "wasm-roles.assets")) {
            val obj = asObject(item, "wasm role entry")
            val role = asString(obj["role"], "wasm.role")
            val path = asString(obj["path"], "wasm.path")
            val sha256 = asString(obj["sha256"], "wasm.sha256")
            val bytes = asLong(obj["bytes"], "wasm.bytes")
            val sourceFilename = asString(obj["sourceFilename"], "wasm.sourceFilename")
            check(role == "app-wasm" || role == "skiko-wasm") { "Unexpected Wasm role '$role'" }
            check(seenRoles.add(role)) { "Duplicate Wasm role '$role'" }
            check(path.matches(Regex("^[0-9a-f]{64}\\.wasm$"))) { "Invalid Wasm filename '$path'" }
            check(path == "$sha256.wasm") { "Wasm filename '$path' does not match sha256 '$sha256'" }
            check(bytes > 0L) { "Empty Wasm asset '$path'" }
            check(byPath.put(path, WasmRoleRecord(role, path, sha256, bytes, sourceFilename)) == null) {
                "Duplicate Wasm filename '$path'"
            }
        }
        check(seenRoles == setOf("app-wasm", "skiko-wasm")) {
            "Expected both app-wasm and skiko-wasm in ${file.name}, found $seenRoles"
        }
        return byPath
    }

    fun parseShellModel(obj: Map<String, Any?>): WebShellModel {
        val schema = asInt(obj["schema"], "model.schema")
        val rendererVersion = asString(obj["rendererVersion"], "model.rendererVersion")
        val protocol = asString(obj["protocol"], "model.protocol")
        val templateHash = asString(obj["templateHash"], "model.templateHash")
        val workerHash = asString(obj["workerHash"], "model.workerHash")
        val assets = asArray(obj["assets"], "model.assets").map { raw ->
            val a = asObject(raw, "model.asset")
            WebAssetRecord(
                role = asString(a["role"], "asset.role"),
                path = asString(a["path"], "asset.path"),
                url = asString(a["url"], "asset.url"),
                sha256 = asString(a["sha256"], "asset.sha256"),
                bytes = asLong(a["bytes"], "asset.bytes"),
                mime = asString(a["mime"], "asset.mime"),
                policy = asString(a["policy"], "asset.policy"),
            )
        }
        return WebShellModel(schema, rendererVersion, protocol, assets, templateHash, workerHash)
    }

    private class SimpleJsonParser(private val input: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= input.length

        fun skipWhitespace() {
            while (pos < input.length && input[pos] in charArrayOf(' ', '\t', '\r', '\n')) pos++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            check(pos < input.length) { "Unexpected end of JSON" }
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected JSON token '${input[pos]}' at index $pos")
            }
        }

        private fun parseLiteral(expected: String, value: Any?): Any? {
            check(input.startsWith(expected, pos)) { "Expected '$expected' at index $pos" }
            pos += expected.length
            return value
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            skipWhitespace()
            val map = linkedMapOf<String, Any?>()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                check(pos < input.length && input[pos] == '"') { "Expected object key at index $pos" }
                val key = parseString()
                skipWhitespace()
                check(pos < input.length && input[pos] == ':') { "Expected ':' after key '$key' at index $pos" }
                pos++
                val value = parseValue()
                check(map.put(key, value) == null) { "Duplicate JSON object key '$key'" }
                skipWhitespace()
                check(pos < input.length) { "Unterminated JSON object" }
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            skipWhitespace()
            val list = mutableListOf<Any?>()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWhitespace()
                check(pos < input.length) { "Unterminated JSON array" }
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val out = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        check(pos < input.length) { "Unterminated string escape" }
                        when (val esc = input[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                check(pos + 4 <= input.length) { "Invalid unicode escape" }
                                val hex = input.substring(pos, pos + 4)
                                out.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("Invalid escape '\\$esc'")
                        }
                    }
                    else -> out.append(ch)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (input[pos] == '-') pos++
            while (pos < input.length && input[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val raw = input.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }
    }
}

@CacheableTask
abstract class FingerprintFontsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fontFiles: ConfigurableFileCollection

    @get:Input
    abstract val pathPrefix: Property<String>

    @get:Input
    abstract val algorithmVersion: Property<String>

    @get:Input
    abstract val expectedCount: Property<Int>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun fingerprint() {
        val prefix = pathPrefix.get()
        val entries = fontFiles.files
            .filter { it.isFile }
            .sortedWith(Comparator { a, b -> WebShellBuildSupport.compareUtf8(a.name, b.name) })
            .map { file ->
                check(file.name.endsWith(".ttf")) { "Expected only .ttf font inputs, got: ${file.name}" }
                val bytes = file.readBytes()
                check(bytes.isNotEmpty()) { "Empty font file: ${file.name}" }
                val logicalPath = "$prefix${file.name}"
                WebShellBuildSupport.validateRelativePath(logicalPath)
                WebShellBuildSupport.FontFingerprint(
                    path = logicalPath,
                    sha256 = WebShellBuildSupport.sha256Hex(bytes),
                    bytes = bytes.size.toLong(),
                )
            }
        check(entries.size == expectedCount.get()) {
            "Expected ${expectedCount.get()} fonts under '$prefix', found ${entries.size}"
        }
        check(entries.map { it.path }.distinct().size == entries.size) {
            "Duplicate font paths under '$prefix'"
        }
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                WebShellBuildSupport.encodeFontFingerprints(algorithmVersion.get(), entries),
                Charsets.UTF_8,
            )
        }
    }
}

val fingerprintThemeFonts = tasks.register<FingerprintFontsTask>("fingerprintThemeFonts") {
    fontFiles.from(
        layout.projectDirectory.dir("theme/src/wasmJsMain/composeResources/font")
            .asFileTree
            .matching { include("*.ttf") },
    )
    pathPrefix.set(WebShellBuildSupport.ThemeFontPrefix)
    algorithmVersion.set(WebShellBuildSupport.FontFingerprintAlgorithmVersion)
    expectedCount.set(WebShellBuildSupport.ThemeFontRoleByPath.size)
    outputFile.set(layout.buildDirectory.file("generated/web-fingerprints/theme-fonts.json"))
}

val fingerprintKatexFonts = tasks.register<FingerprintFontsTask>("fingerprintKatexFonts") {
    fontFiles.from(syncKatexFonts.map { it.destination.asFileTree.matching { include("*.ttf") } })
    pathPrefix.set(WebShellBuildSupport.KatexFontPrefix)
    algorithmVersion.set(WebShellBuildSupport.FontFingerprintAlgorithmVersion)
    expectedCount.set(20)
    outputFile.set(layout.buildDirectory.file("generated/web-fingerprints/katex-fonts.json"))
}

@CacheableTask
abstract class AssembleWebShellTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mermaidDirectory: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rawDistribution: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val wasmRolesFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val themeFontFingerprints: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val katexFontFingerprints: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val indexTemplate: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val gateSource: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val workerSource: RegularFileProperty

    @get:Input
    abstract val applicationVersion: Property<String>

    @get:Input
    abstract val rendererVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun assemble() {
        val rawRoot = rawDistribution.get().asFile
        val outRoot = outputDirectory.get().asFile
        val wasmRoles = WebShellBuildSupport.parseWasmRoles(wasmRolesFile.get().asFile)
        val themeFonts = WebShellBuildSupport.parseFontFingerprints(themeFontFingerprints.get().asFile)
        val katexFonts = WebShellBuildSupport.parseFontFingerprints(katexFontFingerprints.get().asFile)
        val application = applicationVersion.get()
        val protocol = application

        val templateBytes = indexTemplate.get().asFile.readBytes()
        val templateText = templateBytes.decodeToString(throwOnInvalidSequence = true)
        check("<script id=\"kodex-boot-guard\">" in templateText && WEB_BOOT_GUARD_SLOT_ANCHOR !in templateText) {
            "indexTemplate must be the generated Boot-inlined HTML template"
        }
        val templateHash = WebShellBuildSupport.sha256Hex(templateBytes)

        val expectedGateFile = gateSource.get().asFile
        check(expectedGateFile.name == "browser-auth.js") { "Expected gateSource named browser-auth.js, got ${expectedGateFile.name}" }
        val expectedGateBytes = expectedGateFile.readBytes()
        check(expectedGateBytes.isNotEmpty()) { "browser-auth.js must not be empty" }
        expectedGateBytes.decodeToString(throwOnInvalidSequence = true)

        val expectedWorkerFile = workerSource.get().asFile
        check(expectedWorkerFile.name == "sw.js") { "Expected workerSource named sw.js, got ${expectedWorkerFile.name}" }
        val workerBytes = expectedWorkerFile.readBytes()
        check(workerBytes.isNotEmpty()) { "sw.js must not be empty" }
        workerBytes.decodeToString(throwOnInvalidSequence = true)
        val workerHash = WebShellBuildSupport.sha256Hex(workerBytes)

        val rawFiles = rawRoot.walkTopDown()
            .filter { it.isFile }
            .associateBy { it.relativeTo(rawRoot).invariantSeparatorsPath }
        check("sw.js" !in rawFiles) {
            "Unexpected sw.js in raw web distribution; sw.js must come solely from browserWorkerAssets"
        }
        check("kodex-sqlite-client.js" !in rawFiles) {
            "Retired kodex-sqlite-client.js must not appear in raw web distribution"
        }
        val rawIndexBytes = rawFiles["index.html"]?.readBytes()
            ?: error("Missing generated index.html in raw web distribution")
        check(rawIndexBytes.contentEquals(templateBytes)) {
            "Raw web distribution index.html differs from generated Boot-inlined indexTemplate"
        }
        val rawGateBytes = rawFiles["browser-auth.js"]?.readBytes()
            ?: error("Missing compiled browser-auth.js in raw web distribution")
        check(rawGateBytes.contentEquals(expectedGateBytes)) {
            "Raw web distribution browser-auth.js differs from compiled browserGateAssets artifact"
        }

        // Ensure all three SQLite source files are present in raw, then compute atomic group digest g.
        val sqliteBytesByName = linkedMapOf<String, Pair<ByteArray, String>>()
        for (name in WebShellBuildSupport.SqliteFileNames) {
            val file = rawFiles[name] ?: error("Missing SQLite asset in raw distribution: $name")
            val bytes = file.readBytes()
            check(bytes.isNotEmpty()) { "Empty SQLite asset in raw distribution: $name" }
            sqliteBytesByName[name] = bytes to WebShellBuildSupport.sha256Hex(bytes)
        }
        val sqliteGroupDigest = WebShellBuildSupport.sha256Hex(
            WebShellBuildSupport.SqliteFileNames
                .joinToString("\n", postfix = "\n") { name -> "$name:${sqliteBytesByName.getValue(name).second}" }
                .toByteArray(Charsets.UTF_8),
        )
        val sqliteDirRel = "sqlite/$sqliteGroupDigest"

        val assets = mutableListOf<WebShellBuildSupport.WebAssetRecord>()
        val excludedFromRootCopy = setOf("index.html", "sw.js", DownloadMermaidAssets.DevMetadata) + WebShellBuildSupport.SqliteFileNames
        var gateScriptBytes: ByteArray? = null
        var gateStyleBytes: ByteArray? = null

        for ((relPath, file) in rawFiles.entries.sortedWith(Comparator { a, b -> WebShellBuildSupport.compareUtf8(a.key, b.key) })) {
            WebShellBuildSupport.validateRelativePath(relPath)
            if (relPath in excludedFromRootCopy) continue

            val bytes = file.readBytes()
            val sha256 = WebShellBuildSupport.sha256Hex(bytes)
            val byteSize = bytes.size.toLong()

            when {
                relPath == "browser-auth.js" -> {
                    gateScriptBytes = bytes
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = "gate-script",
                        path = relPath,
                        url = "$relPath?h=$sha256",
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "text/javascript",
                        policy = "immutable-sw-startup",
                    )
                }
                relPath == "browser-auth.css" -> {
                    gateStyleBytes = bytes
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = "gate-style",
                        path = relPath,
                        url = "$relPath?h=$sha256",
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "text/css",
                        policy = "immutable-sw-startup",
                    )
                }
                relPath == "kodex-web.js" || relPath == DownloadMermaidAssets.Engine -> {
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = if (relPath == DownloadMermaidAssets.Engine) "mermaid-engine" else "app-script",
                        path = relPath,
                        url = "$relPath?h=$sha256",
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "text/javascript",
                        policy = "immutable-sw-startup",
                    )
                }
                relPath == "kodex-web.js.map" -> {
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = "app-source-map",
                        path = relPath,
                        url = relPath,
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "application/json",
                        policy = "entry",
                    )
                }
                relPath == "kodex-web.js.LICENSE.txt" -> {
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = "app-license",
                        path = relPath,
                        url = relPath,
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "text/plain",
                        policy = "entry",
                    )
                }
                relPath == "version.txt" -> {
                    check(bytes.toString(Charsets.UTF_8) == "$application\n") {
                        "version.txt content does not match application version '$application'"
                    }
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = "version-text",
                        path = relPath,
                        url = relPath,
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "text/plain",
                        policy = "entry",
                    )
                }
                relPath in wasmRoles -> {
                    val expected = wasmRoles.getValue(relPath)
                    check(sha256 == expected.sha256 && byteSize == expected.bytes) {
                        "Wasm digest mismatch between webpack metadata and raw dist for $relPath"
                    }
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = expected.role,
                        path = relPath,
                        url = relPath,
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "application/wasm",
                        policy = "immutable-sw-startup",
                    )
                }
                relPath in themeFonts -> {
                    val expected = themeFonts.getValue(relPath)
                    check(sha256 == expected.sha256 && byteSize == expected.bytes) {
                        "Theme font digest mismatch between isolated fingerprint and raw dist for $relPath"
                    }
                    val role = WebShellBuildSupport.ThemeFontRoleByPath[relPath]
                        ?: error("Unknown theme font path: $relPath")
                    val policy = if (role.startsWith("startup-font-")) "immutable-sw-startup" else "immutable-sw-lazy"
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = role,
                        path = relPath,
                        url = "$relPath?h=$sha256",
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "font/ttf",
                        policy = policy,
                    )
                }
                relPath in katexFonts -> {
                    val expected = katexFonts.getValue(relPath)
                    check(sha256 == expected.sha256 && byteSize == expected.bytes) {
                        "KaTeX font digest mismatch between isolated fingerprint and raw dist for $relPath"
                    }
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = "katex-font",
                        path = relPath,
                        url = "$relPath?h=$sha256",
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = "font/ttf",
                        policy = "immutable-sw-lazy",
                    )
                }
                relPath in WebShellBuildSupport.InstallAssets -> {
                    val spec = WebShellBuildSupport.InstallAssets.getValue(relPath)
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = spec.role,
                        path = relPath,
                        url = relPath,
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = spec.mime,
                        policy = "entry",
                    )
                }
                relPath in WebShellBuildSupport.ExpectedNoticePaths -> {
                    check(byteSize > 0L) { "Empty notice file: $relPath" }
                    assets += WebShellBuildSupport.WebAssetRecord(
                        role = "third-party-notice",
                        path = relPath,
                        url = relPath,
                        sha256 = sha256,
                        bytes = byteSize,
                        mime = WebShellBuildSupport.noticeMimeFor(relPath),
                        policy = "entry",
                    )
                }
                else -> error("Unknown or unexpected file in raw web distribution: $relPath")
            }
        }

        // Add sw.js and the grouped SQLite files.
        assets += WebShellBuildSupport.WebAssetRecord(
            role = "service-worker",
            path = "sw.js",
            url = "sw.js",
            sha256 = workerHash,
            bytes = workerBytes.size.toLong(),
            mime = "text/javascript",
            policy = "entry",
        )
        for (name in WebShellBuildSupport.SqliteFileNames) {
            val (bytes, sha256) = sqliteBytesByName.getValue(name)
            val groupedPath = "$sqliteDirRel/$name"
            assets += WebShellBuildSupport.WebAssetRecord(
                role = WebShellBuildSupport.SqliteRoleByFileName.getValue(name),
                path = groupedPath,
                url = groupedPath,
                sha256 = sha256,
                bytes = bytes.size.toLong(),
                mime = if (name.endsWith(".wasm")) "application/wasm" else "text/javascript",
                policy = "immutable-http",
            )
        }

        val sortedAssets = assets.sortedWith(WebShellBuildSupport.assetComparator)
        val byPath = sortedAssets.associateBy { it.path }
        check(byPath.size == sortedAssets.size) { "Duplicate asset path detected in manifest model" }
        val byRole = sortedAssets.groupBy { it.role }
        for (uniqueRole in WebShellBuildSupport.UniqueRoles) {
            val matches = byRole[uniqueRole].orEmpty()
            check(matches.size == 1) { "Expected cardinality 1 for role '$uniqueRole', found ${matches.size}" }
        }
        check(byRole["katex-font"].orEmpty().size == 20) {
            "Expected 20 katex-font entries, found ${byRole["katex-font"].orEmpty().size}"
        }
        check(byRole["third-party-notice"].orEmpty().size == WebShellBuildSupport.ExpectedNoticePaths.size) {
            "Expected ${WebShellBuildSupport.ExpectedNoticePaths.size} third-party-notice entries"
        }

        val model = WebShellBuildSupport.WebShellModel(
            schema = WebShellBuildSupport.ManifestSchemaVersion,
            rendererVersion = rendererVersion.get(),
            protocol = protocol,
            assets = sortedAssets,
            templateHash = templateHash,
            workerHash = workerHash,
        )
        val canonicalModelJson = WebShellBuildSupport.encodeCanonicalModel(model)
        val release = WebShellBuildSupport.sha256Hex(canonicalModelJson.toByteArray(Charsets.UTF_8))

        val gateScript = byRole.getValue("gate-script").single()
        val gateStyle = byRole.getValue("gate-style").single()
        val appScript = byRole.getValue("app-script").single()
        val sqliteWorker = byRole.getValue("sqlite-worker").single()
        check(sqliteWorker.path.matches(Regex("^sqlite/[0-9a-f]{64}/kodex-sqlite\\.worker\\.js$"))) {
            "Unexpected production sqlite-worker path: ${sqliteWorker.path}"
        }

        val embeddedManifestJson = WebShellBuildSupport.encodeEmbeddedManifest(release, canonicalModelJson)
        var renderedHtml = WebShellBuildSupport.replaceExactOnce(
            templateText, """data-asset-mode="development"""", """data-asset-mode="production"""", "asset mode",
        )
        renderedHtml = WebShellBuildSupport.replaceExactOnce(
            renderedHtml,
            """<link rel="stylesheet" href="./browser-auth.css">""",
            """<link rel="stylesheet" href="./${gateStyle.url}" integrity="${WebShellBuildSupport.sriSha256(requireNotNull(gateStyleBytes))}" crossorigin="anonymous">""",
            "gate-style link",
        )
        renderedHtml = WebShellBuildSupport.replaceExactOnce(
            renderedHtml,
            """<script id="kodex-shell-manifest" type="application/json">{}</script>""",
            """<script id="kodex-shell-manifest" type="application/json">${WebShellBuildSupport.escapeForHtmlScript(embeddedManifestJson)}</script>""",
            "kodex-shell-manifest script",
        )
        renderedHtml = WebShellBuildSupport.replaceExactOnce(
            renderedHtml,
            """<div id="kodex-app" hidden data-module="./kodex-web.js"></div>""",
            """<div id="kodex-app" hidden data-module="./${appScript.url}" data-sqlite-worker="./${sqliteWorker.url}"></div>""",
            "kodex-app root",
        )
        renderedHtml = WebShellBuildSupport.replaceExactOnce(
            renderedHtml,
            """<script id="kodex-gate-script" type="module" src="./browser-auth.js"></script>""",
            """<script id="kodex-gate-script" type="module" src="./${gateScript.url}" integrity="${WebShellBuildSupport.sriSha256(requireNotNull(gateScriptBytes))}" crossorigin="anonymous"></script>""",
            "gate-script module",
        )

        WebShellBuildSupport.checkMermaidDistribution(
            renderedHtml, byRole, rawRoot, mermaidDirectory.get().asFile, wasmRolesFile.get().asFile,
        )
        val renderedHtmlBytes = renderedHtml.toByteArray(Charsets.UTF_8)
        val indexSha256 = WebShellBuildSupport.sha256Hex(renderedHtmlBytes)
        val manifestFileText = WebShellBuildSupport.encodeManifestFile(release, canonicalModelJson, indexSha256)

        // Sync clean final output tree, excluding root SQLite files and raw index.html/sw.js.
        files.sync {
            from(rawRoot) {
                exclude("index.html", "sw.js", DownloadMermaidAssets.DevMetadata)
                exclude(WebShellBuildSupport.SqliteFileNames)
            }
            into(outRoot)
        }

        val sqliteOutDir = outRoot.resolve(sqliteDirRel).apply { mkdirs() }
        for (name in WebShellBuildSupport.SqliteFileNames) {
            sqliteOutDir.resolve(name).writeBytes(sqliteBytesByName.getValue(name).first)
        }
        WebShellBuildSupport.verifySqliteRelativeClosure(sqliteOutDir)

        outRoot.resolve("sw.js").writeBytes(workerBytes)
        outRoot.resolve("index.html").writeBytes(renderedHtmlBytes)
        outRoot.resolve("asset-manifest.json").writeText(manifestFileText, Charsets.UTF_8)
    }
}

@CacheableTask
abstract class VerifyWebMathAssetsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mermaidDirectory: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val webpackMetadata: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val distributionDirectory: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val noticeSourceDirectory: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val composeNoticesDirectory: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val themeFontFingerprints: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val katexFontFingerprints: RegularFileProperty

    @get:Input
    abstract val expectedProtocolVersion: Property<String>

    @get:OutputFile
    abstract val verificationReport: RegularFileProperty

    @TaskAction
    fun verify() {
        val root = distributionDirectory.get().asFile
        val noticeSource = noticeSourceDirectory.get().asFile
        val themeFonts = WebShellBuildSupport.parseFontFingerprints(themeFontFingerprints.get().asFile)
        val katexFonts = WebShellBuildSupport.parseFontFingerprints(katexFontFingerprints.get().asFile)

        // 1. Preserve original 20 KaTeX fonts and LaTeX notice verification.
        val katexDir = root.resolve(WebShellBuildSupport.KatexFontPrefix)
        val bundledKatex = katexDir.listFiles { file -> file.isFile && file.name.endsWith(".ttf") }.orEmpty()
        check(bundledKatex.size == 20 && bundledKatex.all { file -> file.length() > 0L }) {
            "Expected all 20 KaTeX fonts from latex-fonts-katex in the web distribution"
        }
        for (name in listOf("LICENSE", "THIRD_PARTY_NOTICES.md")) {
            check(root.resolve("third-party/latex/$name").readBytes()
                .contentEquals(noticeSource.resolve(name).readBytes())) {
                "Incorrect LaTeX notice in the web distribution: $name"
            }
        }
        val composeNoticesSource = composeNoticesDirectory.get().asFile
        for (rel in listOf(
            "third-party/compose-ui/LICENSE.txt",
            "third-party/compose-ui/NOTICE.md",
            "third-party/compose-ui-text/LICENSE.txt",
            "third-party/compose-ui-text/NOTICE.md",
        )) {
            val actual = root.resolve(rel)
            val expected = composeNoticesSource.resolve(rel)
            check(actual.isFile && actual.length() > 0L && actual.readBytes().contentEquals(expected.readBytes())) {
                "Incorrect or missing Compose notice in the web distribution: $rel"
            }
        }
        check(
            !root.resolve("third-party/compose-ui/NOTICE.md").readBytes()
                .contentEquals(root.resolve("third-party/compose-ui-text/NOTICE.md").readBytes()),
        ) {
            "third-party/compose-ui/NOTICE.md and third-party/compose-ui-text/NOTICE.md must remain distinct"
        }

        // 2. Verify no root-level SQLite duplicates and no intermediate webpack role map leak.
        for (forbidden in WebShellBuildSupport.SqliteFileNames + listOf("kodex-sqlite-client.js", "wasm-roles.json")) {
            check(!root.resolve(forbidden).exists()) {
                "Forbidden file present at web distribution root: $forbidden"
            }
        }

        // 3. Parse and verify asset-manifest.json self-consistency.
        val manifestFile = root.resolve("asset-manifest.json")
        check(manifestFile.isFile) { "Missing asset-manifest.json in web distribution" }
        val manifestObj = WebShellBuildSupport.asObject(
            WebShellBuildSupport.parseJson(manifestFile.readText(Charsets.UTF_8)),
            "asset-manifest.json",
        )
        val release = WebShellBuildSupport.asString(manifestObj["release"], "release")
        val indexSha256 = WebShellBuildSupport.asString(manifestObj["indexSha256"], "indexSha256")
        val model = WebShellBuildSupport.parseShellModel(
            WebShellBuildSupport.asObject(manifestObj["model"], "model"),
        )
        check(model.schema == WebShellBuildSupport.ManifestSchemaVersion) { "Unexpected manifest schema ${model.schema}" }
        check(model.rendererVersion == WebShellBuildSupport.RendererVersion) {
            "Unexpected rendererVersion '${model.rendererVersion}'"
        }
        check(model.protocol == expectedProtocolVersion.get()) {
            "Manifest protocol '${model.protocol}' does not match '${expectedProtocolVersion.get()}'"
        }

        val sortedAssets = model.assets.sortedWith(WebShellBuildSupport.assetComparator)
        check(model.assets == sortedAssets) { "Manifest assets are not sorted by UTF-8 (role, path)" }

        val canonicalModelJson = WebShellBuildSupport.encodeCanonicalModel(model)
        val recomputedRelease = WebShellBuildSupport.sha256Hex(canonicalModelJson.toByteArray(Charsets.UTF_8))
        check(recomputedRelease == release) {
            "Manifest release digest mismatch: expected $recomputedRelease, got $release"
        }

        // 4. Verify index.html digest, embedded manifest, SRI, module URL, and SQLite worker URL.
        val indexFile = root.resolve("index.html")
        val indexBytes = indexFile.readBytes()
        check(indexBytes.size <= 256 * 1024) {
            "Production index.html exceeds 256 KiB budget: ${indexBytes.size} bytes"
        }
        check(WebShellBuildSupport.sha256Hex(indexBytes) == indexSha256) {
            "index.html SHA-256 does not match asset-manifest.json indexSha256"
        }
        val indexText = indexBytes.toString(Charsets.UTF_8)
        check("<script id=\"kodex-boot-guard\">" in indexText && WEB_BOOT_GUARD_SLOT_ANCHOR !in indexText) {
            "Production index.html is missing inline Boot guard or retains unreplaced slot anchor"
        }
        val embeddedPrefix = """<script id="kodex-shell-manifest" type="application/json">"""
        val start = indexText.indexOf(embeddedPrefix)
        check(start >= 0) { "index.html is missing kodex-shell-manifest script tag" }
        val end = indexText.indexOf("</script>", start + embeddedPrefix.length)
        check(end > start) { "Unterminated kodex-shell-manifest script tag in index.html" }
        val embeddedRaw = indexText.substring(start + embeddedPrefix.length, end)
        check(!embeddedRaw.contains('<')) { "Embedded manifest JSON in index.html contains unescaped '<'" }
        val embeddedObj = WebShellBuildSupport.asObject(
            WebShellBuildSupport.parseJson(embeddedRaw),
            "embedded index.html manifest",
        )
        check(WebShellBuildSupport.asString(embeddedObj["release"], "embedded.release") == release) {
            "Embedded index.html release does not match asset-manifest.json"
        }
        val embeddedModel = WebShellBuildSupport.parseShellModel(
            WebShellBuildSupport.asObject(embeddedObj["model"], "embedded.model"),
        )
        check(WebShellBuildSupport.encodeCanonicalModel(embeddedModel) == canonicalModelJson) {
            "Embedded index.html model does not match asset-manifest.json model"
        }

        // 5. Verify 1:1 file coverage between manifest assets and physical distribution files.
        val distFiles = root.walkTopDown()
            .filter { it.isFile }
            .associateBy { it.relativeTo(root).invariantSeparatorsPath }
        val expectedAssetPaths = model.assets.map { it.path }.toSet()
        val actualNonMetaPaths = distFiles.keys - setOf("index.html", "asset-manifest.json")
        check(distFiles.keys.none { it.endsWith("/kodex-sqlite-client.js") || it == "kodex-sqlite-client.js" }) {
            "Retired kodex-sqlite-client.js must not appear in production web distribution"
        }
        val unexpectedMaps = distFiles.keys.filter { it.endsWith(".map") && it != "kodex-web.js.map" }.sorted()
        check(unexpectedMaps.isEmpty()) {
            "Unexpected source maps in production web distribution: $unexpectedMaps"
        }
        check(expectedAssetPaths == actualNonMetaPaths) {
            val extra = (actualNonMetaPaths - expectedAssetPaths).sorted()
            val missing = (expectedAssetPaths - actualNonMetaPaths).sorted()
            "Web distribution file set differs from manifest. Extra=$extra, Missing=$missing"
        }

        val byRole = model.assets.groupBy { it.role }
        WebShellBuildSupport.checkInstallAssets(root, indexText, model.assets)
        WebShellBuildSupport.checkMermaidDistribution(
            indexText, byRole, root, mermaidDirectory.get().asFile, webpackMetadata.get().asFile,
        )
        for (uniqueRole in WebShellBuildSupport.UniqueRoles) {
            val matches = byRole[uniqueRole].orEmpty()
            check(matches.size == 1) { "Expected cardinality 1 for role '$uniqueRole', found ${matches.size}" }
        }
        check(byRole["katex-font"].orEmpty().size == 20) {
            "Expected 20 katex-font entries in manifest, found ${byRole["katex-font"].orEmpty().size}"
        }
        check(byRole["third-party-notice"].orEmpty().size == WebShellBuildSupport.ExpectedNoticePaths.size) {
            "Expected ${WebShellBuildSupport.ExpectedNoticePaths.size} third-party-notice entries in manifest"
        }
        for (asset in model.assets) {
            WebShellBuildSupport.validateRelativePath(asset.path)
            val file = distFiles.getValue(asset.path)
            val bytes = file.readBytes()
            check(bytes.size.toLong() == asset.bytes) { "Byte size mismatch for ${asset.path}" }
            check(WebShellBuildSupport.sha256Hex(bytes) == asset.sha256) { "SHA-256 mismatch for ${asset.path}" }
            when (asset.path) {
                in themeFonts -> {
                    val fp = themeFonts.getValue(asset.path)
                    check(fp.sha256 == asset.sha256 && fp.bytes == asset.bytes) {
                        "Theme font fingerprint mismatch for ${asset.path}"
                    }
                }
                in katexFonts -> {
                    val fp = katexFonts.getValue(asset.path)
                    check(fp.sha256 == asset.sha256 && fp.bytes == asset.bytes) {
                        "KaTeX font fingerprint mismatch for ${asset.path}"
                    }
                }
            }
        }

        // 6. Verify exactly two root Wasm assets, JS references, source map, SW hash, and SQLite group closure.
        val rootWasms = distFiles.keys.filter { '/' !in it && it.endsWith(".wasm") }.sorted()
        val appWasm = byRole.getValue("app-wasm").single()
        val skikoWasm = byRole.getValue("skiko-wasm").single()
        check(rootWasms == listOf(appWasm.path, skikoWasm.path).sorted()) {
            "Expected only app-wasm and skiko-wasm at distribution root, found: $rootWasms"
        }
        val appJsText = root.resolve("kodex-web.js").readText(Charsets.UTF_8)
        check(appJsText.contains(appWasm.path) && appJsText.contains(skikoWasm.path)) {
            "kodex-web.js does not reference both fingerprinted Wasm binaries"
        }
        val mapObj = WebShellBuildSupport.asObject(
            WebShellBuildSupport.parseJson(root.resolve("kodex-web.js.map").readText(Charsets.UTF_8)),
            "kodex-web.js.map",
        )
        check(WebShellBuildSupport.asInt(mapObj["version"], "map.version") == 3 &&
            WebShellBuildSupport.asString(mapObj["file"], "map.file") == "kodex-web.js") {
            "Invalid kodex-web.js.map metadata"
        }
        val swAsset = byRole.getValue("service-worker").single()
        check(swAsset.path == "sw.js" && swAsset.url == "sw.js" && swAsset.policy == "entry") {
            "Unexpected service-worker manifest entry: $swAsset"
        }
        check(swAsset.sha256 == model.workerHash) { "sw.js SHA-256 does not match model.workerHash" }

        val versionTextAsset = byRole.getValue("version-text").single()
        check(
            versionTextAsset.path == "version.txt" &&
                versionTextAsset.url == "version.txt" &&
                versionTextAsset.mime == "text/plain" &&
                versionTextAsset.policy == "entry",
        ) {
            "Unexpected version-text manifest entry: $versionTextAsset"
        }
        val expectedVersionText = "${expectedProtocolVersion.get()}\n"
        val actualVersionText = root.resolve("version.txt").readText(Charsets.UTF_8)
        check(actualVersionText == expectedVersionText) {
            "version.txt content does not match expected protocol '${expectedProtocolVersion.get()}' plus LF"
        }

        val sqliteWorker = byRole.getValue("sqlite-worker").single()
        check(
            sqliteWorker.path == sqliteWorker.url &&
                sqliteWorker.policy == "immutable-http" &&
                sqliteWorker.path.matches(Regex("^sqlite/[0-9a-f]{64}/kodex-sqlite\\.worker\\.js$")),
        ) {
            "Unexpected sqlite-worker manifest entry: $sqliteWorker"
        }
        val sqliteDir = root.resolve(sqliteWorker.path).parentFile
        WebShellBuildSupport.verifySqliteRelativeClosure(sqliteDir)

        val gateScript = byRole.getValue("gate-script").single()
        val gateStyle = byRole.getValue("gate-style").single()
        val appScript = byRole.getValue("app-script").single()
        check(indexText.contains("""href="./${gateStyle.url}" integrity="${WebShellBuildSupport.sriSha256(root.resolve(gateStyle.path).readBytes())}"""")) {
            "index.html is missing fingerprinted gate-style link or SRI"
        }
        check(indexText.contains("""src="./${gateScript.url}" integrity="${WebShellBuildSupport.sriSha256(root.resolve(gateScript.path).readBytes())}"""")) {
            "index.html is missing fingerprinted gate-script tag or SRI"
        }
        check(indexText.contains("""data-module="./${appScript.url}" data-sqlite-worker="./${sqliteWorker.url}"""")) {
            "index.html is missing fingerprinted data-module or data-sqlite-worker attributes"
        }
        check("data-sqlite-client" !in indexText) {
            "Retired data-sqlite-client attribute must not appear in production index.html"
        }

        verificationReport.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                "release=$release\nindexSha256=$indexSha256\nassets=${model.assets.size}\n",
                Charsets.UTF_8,
            )
        }
    }
}

@CacheableTask
abstract class GenerateWebChecksumsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val distributionDirectory: DirectoryProperty

    @get:OutputFile
    abstract val checksumsFile: RegularFileProperty

    @TaskAction
    fun generateChecksums() {
        val root = distributionDirectory.get().asFile
        val lines = root.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
            .joinToString("") { file ->
                val hash = WebShellBuildSupport.sha256Hex(file.readBytes())
                "$hash  ${file.relativeTo(root).invariantSeparatorsPath}\n"
            }
        checksumsFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(lines, Charsets.UTF_8)
        }
    }
}

val rawWebDistributionDir = layout.buildDirectory.dir("dist/wasmJs/productionExecutableRaw")
val productionExecutable = (kotlin.targets.getByName("wasmJs") as KotlinWasmTargetDsl)
    .binaries.single { it.name == "productionExecutable" }
productionExecutable.distribution.outputDirectory.set(rawWebDistributionDir)

val webpackRolesFile = layout.buildDirectory.file("generated/web-webpack-meta/wasm-roles.json")
val productionWebpackTask = tasks.named("wasmJsBrowserProductionWebpack") {
    outputs.file(webpackRolesFile)
}
val rawBrowserDistributionTask = tasks.named<Sync>("wasmJsBrowserDistribution")

val assembleWebShell = tasks.register<AssembleWebShellTask>("assembleWebShell") {
    dependsOn(rawBrowserDistributionTask, productionWebpackTask)
    rawDistribution.set(rawWebDistributionDir)
    mermaidDirectory.set(prepareMermaidAssets.flatMap { it.destination })
    wasmRolesFile.set(webpackRolesFile)
    themeFontFingerprints.set(fingerprintThemeFonts.flatMap { it.outputFile })
    katexFontFingerprints.set(fingerprintKatexFonts.flatMap { it.outputFile })
    indexTemplate.set(injectWebBootTemplate.flatMap { it.outputFile })
    gateSource.set(layout.file(browserGateAssets.flatMap { it.elements }.map { files -> files.single().asFile }))
    workerSource.set(layout.file(browserWorkerAssets.flatMap { it.elements }.map { files -> files.single().asFile }))
    applicationVersion.set(releaseVersion)
    rendererVersion.set(WebShellBuildSupport.RendererVersion)
    outputDirectory.set(layout.buildDirectory.dir("dist/wasmJs/productionExecutable"))
}

val verifyWebMathAssets = tasks.register<VerifyWebMathAssetsTask>("verifyWebMathAssets") {
    distributionDirectory.set(assembleWebShell.flatMap { it.outputDirectory })
    mermaidDirectory.set(prepareMermaidAssets.flatMap { it.destination })
    webpackMetadata.set(webpackRolesFile)
    dependsOn(productionWebpackTask)
    noticeSourceDirectory.set(layout.projectDirectory.dir("licenses/latex"))
    composeNoticesDirectory.set(webCompatibilityNotices.flatMap { it.destination })
    themeFontFingerprints.set(fingerprintThemeFonts.flatMap { it.outputFile })
    katexFontFingerprints.set(fingerprintKatexFonts.flatMap { it.outputFile })
    expectedProtocolVersion.set(releaseVersion)
    verificationReport.set(layout.buildDirectory.file("reports/web/web-assets-verified.txt"))
}

// Preserve CLI compatibility when invoking :app-web:wasmJsBrowserDistribution directly,
// while every downstream consumer depends on verifyWebMathAssets's explicit output provider.
rawBrowserDistributionTask.configure {
    finalizedBy(verifyWebMathAssets)
}

val verifiedWebDistribution = verifyWebMathAssets.map { it.distributionDirectory.get() }

configurations.create("webDistributionElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(verifiedWebDistribution) {
        builtBy(verifyWebMathAssets)
    }
}

val webChecksums = tasks.register<GenerateWebChecksumsTask>("webChecksums") {
    dependsOn(verifyWebMathAssets)
    distributionDirectory.set(verifiedWebDistribution)
    checksumsFile.set(layout.buildDirectory.file("reports/web/SHA256SUMS"))
}

val webArchive = tasks.register<Zip>("webArchive") {
    dependsOn(verifyWebMathAssets, webChecksums)
    archiveBaseName.set("kodex-web")
    archiveVersion.set(releaseVersion)
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(verifiedWebDistribution)
    from(webChecksums.flatMap { it.checksumsFile })
}
