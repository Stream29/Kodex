import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

private const val EDGE_FILENAME: String = "edge.sql"
private const val POSTGRES_VERSION_RESOURCE_FILENAME: String = "kodex-postgres-version.txt"
private const val PERSISTENCE_SCHEMA_PACKAGE: String = "io.github.stream29.kodex.app.backend.persistence.schema"
private const val GENERATED_PERSISTENCE_VERSIONS_REL_PATH: String =
    "io/github/stream29/kodex/app/backend/persistence/schema/GeneratedKodexPersistenceVersions.kt"

private val EDGE_SOURCE_PREFIX_BYTES: ByteArray = "\\set edge_source ".toByteArray(StandardCharsets.US_ASCII)
private val EDGE_TARGET_PREFIX_BYTES: ByteArray = "\\set edge_target ".toByteArray(StandardCharsets.US_ASCII)
private val LEGACY33_BYTES: ByteArray = "legacy33".toByteArray(StandardCharsets.US_ASCII)

internal sealed interface KodexSchemaEdgeSource {
    object Legacy33 : KodexSchemaEdgeSource {
        override fun toString(): String = "legacy33"
    }

    data class SemVer(
        val version: KodexSemVer,
    ) : KodexSchemaEdgeSource {
        override fun toString(): String = version.canonical
    }
}

internal data class ParsedStructuralEdge(
    val dirName: String,
    val source: KodexSchemaEdgeSource,
    val target: KodexSemVer,
)

private fun describePathNoFollow(path: Path): String = when {
    Files.isSymbolicLink(path) -> "symlink"
    !Files.exists(path, LinkOption.NOFOLLOW_LINKS) -> "missing"
    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> "dir"
    Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> "file"
    else -> "other"
}

abstract class KodexMaintenanceToEntriesValueSource :
    ValueSource<List<String>, KodexMaintenanceToEntriesValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val settingsDirectory: DirectoryProperty
    }

    override fun obtain(): List<String> {
        val root = parameters.settingsDirectory.get().asFile.toPath()
        val versionTxtKind = describePathNoFollow(root.resolve("version.txt"))
        val scriptsPath = root.resolve("scripts")
        val scriptsKind = describePathNoFollow(scriptsPath)
        val maintenancePath = scriptsPath.resolve("maintenance")
        val maintenanceKind = if (scriptsKind == "dir") describePathNoFollow(maintenancePath) else "na"

        val entries = mutableListOf(
            "meta:version_txt:$versionTxtKind",
            "meta:scripts:$scriptsKind",
            "meta:maintenance:$maintenanceKind",
        )

        if (scriptsKind == "dir" && maintenanceKind == "dir") {
            val childNames = Files.list(maintenancePath).use { stream ->
                val matched = mutableListOf<String>()
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    val childName = iterator.next().fileName.toString()
                    if (childName.startsWith("to-")) {
                        matched.add(childName)
                    }
                }
                matched.sort()
                matched
            }
            for (name in childNames) {
                val entryPath = maintenancePath.resolve(name)
                val entryKind = describePathNoFollow(entryPath)
                val edgeKind = if (entryKind == "dir") {
                    describePathNoFollow(entryPath.resolve(EDGE_FILENAME))
                } else {
                    "na"
                }
                entries.add("to:$entryKind:$edgeKind:$name")
            }
        }
        return entries.toList()
    }
}

fun Project.kodexMaintenanceToEntriesSnapshot(): Provider<List<String>> =
    providers.of(KodexMaintenanceToEntriesValueSource::class.java) {
        parameters.settingsDirectory.set(layout.settingsDirectory)
    }

fun kodexMaintenanceToEntryNames(snapshot: Provider<List<String>>): Provider<List<String>> =
    snapshot.map { entries ->
        entries.mapNotNull { entry ->
            if (entry.startsWith("to:")) {
                val parts = entry.split(":", limit = 4)
                require(parts.size == 4) { "Malformed tracked maintenance entry descriptor: $entry" }
                parts[3]
            } else {
                null
            }
        }
    }

internal fun parseStrictEdgeSqlBytes(dirName: String, bytes: ByteArray): ParsedStructuralEdge {
    val label = "scripts/maintenance/$dirName/$EDGE_FILENAME"
    require(bytes.isNotEmpty()) { "$label must not be empty" }

    val lfPositions = IntArray(2)
    var lfCount = 0
    for (index in bytes.indices) {
        val value = bytes[index].toInt() and 0xFF
        if (value == 0x0A) {
            require(lfCount < 2) {
                "$label must contain exactly two ASCII lines each terminated by LF"
            }
            lfPositions[lfCount] = index
            lfCount += 1
        } else {
            require(value in 0x20..0x7E) {
                "$label contains illegal byte 0x${value.toString(16).padStart(2, '0')} at index $index; " +
                    "expected strict ASCII without BOM, CR, tabs, or non-ASCII bytes"
            }
        }
    }
    require(lfCount == 2 && lfPositions[1] == bytes.lastIndex) {
        "$label must contain exactly two ASCII lines each terminated by LF"
    }

    val line1 = bytes.copyOfRange(0, lfPositions[0])
    val line2 = bytes.copyOfRange(lfPositions[0] + 1, lfPositions[1])

    require(
        line1.size > EDGE_SOURCE_PREFIX_BYTES.size &&
            line1.copyOfRange(0, EDGE_SOURCE_PREFIX_BYTES.size).contentEquals(EDGE_SOURCE_PREFIX_BYTES),
    ) {
        "$label line 1 must start with '\\set edge_source '"
    }
    require(
        line2.size > EDGE_TARGET_PREFIX_BYTES.size &&
            line2.copyOfRange(0, EDGE_TARGET_PREFIX_BYTES.size).contentEquals(EDGE_TARGET_PREFIX_BYTES),
    ) {
        "$label line 2 must start with '\\set edge_target '"
    }

    val sourceBytes = line1.copyOfRange(EDGE_SOURCE_PREFIX_BYTES.size, line1.size)
    val source: KodexSchemaEdgeSource = if (sourceBytes.contentEquals(LEGACY33_BYTES)) {
        KodexSchemaEdgeSource.Legacy33
    } else {
        KodexSchemaEdgeSource.SemVer(
            parseStrictKodexSemVerBytes(
                bytes = sourceBytes,
                allowSingleTrailingLf = false,
                sourceLabel = "$label edge_source",
            ),
        )
    }

    val targetBytes = line2.copyOfRange(EDGE_TARGET_PREFIX_BYTES.size, line2.size)
    val target = parseStrictKodexSemVerBytes(
        bytes = targetBytes,
        allowSingleTrailingLf = false,
        sourceLabel = "$label edge_target",
    )

    val expectedDirName = "to-${target.major}-${target.minor}-${target.patch}"
    require(dirName == expectedDirName) {
        "Structural edge directory '$dirName' does not match canonical edge_target '$expectedDirName' (${target.canonical})"
    }

    return ParsedStructuralEdge(
        dirName = dirName,
        source = source,
        target = target,
    )
}

internal fun validateStructuralEdgeChain(
    applicationVersion: KodexSemVer,
    edges: List<ParsedStructuralEdge>,
): List<ParsedStructuralEdge> {
    require(edges.isNotEmpty()) {
        "Structural edge chain under scripts/maintenance/to-* must not be empty"
    }

    val seenTargets = mutableSetOf<KodexSemVer>()
    val edgeBySource = mutableMapOf<KodexSchemaEdgeSource, ParsedStructuralEdge>()
    var rootEdge: ParsedStructuralEdge? = null

    for (edge in edges) {
        require(seenTargets.add(edge.target)) {
            "Duplicate structural edge target ${edge.target.canonical}"
        }
        require(edge.target <= applicationVersion) {
            "Structural edge ${edge.dirName} target ${edge.target.canonical} exceeds application version ${applicationVersion.canonical}"
        }
        when (val src = edge.source) {
            KodexSchemaEdgeSource.Legacy33 -> {
                val existingRoot = rootEdge
                if (existingRoot != null) {
                    throw IllegalArgumentException(
                        "Multiple legacy33 root structural edges found: '${existingRoot.dirName}' and '${edge.dirName}'",
                    )
                }
                rootEdge = edge
            }
            is KodexSchemaEdgeSource.SemVer -> {
                require(src.version < edge.target) {
                    "Structural edge ${edge.dirName} must strictly increase (${src.version.canonical} -> ${edge.target.canonical})"
                }
            }
        }
        val previousForSource = edgeBySource.put(edge.source, edge)
        if (previousForSource != null) {
            throw IllegalArgumentException(
                "Fork detected in structural edge chain at source '${edge.source}': " +
                    "'${previousForSource.dirName}' and '${edge.dirName}'",
            )
        }
    }

    require(rootEdge != null) {
        "Structural edge chain must start with a single edge whose edge_source is 'legacy33'"
    }

    val orderedChain = mutableListOf<ParsedStructuralEdge>()
    val visitedTargets = mutableSetOf<KodexSemVer>()
    var cursor: KodexSchemaEdgeSource = KodexSchemaEdgeSource.Legacy33
    while (true) {
        val next = edgeBySource[cursor] ?: break
        require(visitedTargets.add(next.target)) {
            "Cycle detected in structural edge chain at ${next.target.canonical}"
        }
        if (orderedChain.isNotEmpty()) {
            val prevTarget = orderedChain[orderedChain.lastIndex].target
            require(prevTarget < next.target) {
                "Structural edge chain must strictly increase (${prevTarget.canonical} -> ${next.target.canonical})"
            }
        }
        orderedChain.add(next)
        cursor = KodexSchemaEdgeSource.SemVer(next.target)
    }

    require(orderedChain.size == edges.size) {
        val orphans = edges
            .filter { it.target !in visitedTargets }
            .map { it.dirName }
            .sorted()
        "Disconnected or orphaned structural edge(s) outside the legacy33 chain: $orphans"
    }

    return orderedChain.toList()
}

private fun renderGeneratedPersistenceVersionsKotlin(
    applicationVersion: KodexSemVer,
    orderedChain: List<ParsedStructuralEdge>,
): String {
    val chainEntries = orderedChain.joinToString(separator = "\n") { edge ->
        val sourceExpr = when (val src = edge.source) {
            KodexSchemaEdgeSource.Legacy33 -> "GeneratedKodexSchemaSource.Legacy33"
            is KodexSchemaEdgeSource.SemVer ->
                "GeneratedKodexSchemaSource.SemVer(GeneratedKodexSemVer(${src.version.major}, ${src.version.minor}, ${src.version.patch}))"
        }
        """
            GeneratedKodexSchemaEdge(
                directoryName = "${edge.dirName}",
                source = $sourceExpr,
                target = GeneratedKodexSemVer(${edge.target.major}, ${edge.target.minor}, ${edge.target.patch}),
            ),
        """.trimIndent().prependIndent("            ")
    }

    return """
package $PERSISTENCE_SCHEMA_PACKAGE

import java.util.Collections

internal data class GeneratedKodexSemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<GeneratedKodexSemVer> {
    init {
        require(major >= 0) { "major must be non-negative: ${'$'}major" }
        require(minor >= 0) { "minor must be non-negative: ${'$'}minor" }
        require(patch >= 0) { "patch must be non-negative: ${'$'}patch" }
    }

    val canonical: String
        get() = "${'$'}major.${'$'}minor.${'$'}patch"

    override fun compareTo(other: GeneratedKodexSemVer): Int {
        val majorCmp = major.compareTo(other.major)
        if (majorCmp != 0) return majorCmp
        val minorCmp = minor.compareTo(other.minor)
        if (minorCmp != 0) return minorCmp
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = canonical
}

internal sealed interface GeneratedKodexSchemaSource {
    val token: String

    data object Legacy33 : GeneratedKodexSchemaSource {
        const val LegacyVersionInt: Int = 33
        override val token: String = "legacy33"
    }

    data class SemVer(
        val version: GeneratedKodexSemVer,
    ) : GeneratedKodexSchemaSource {
        override val token: String
            get() = version.canonical
    }
}

internal data class GeneratedKodexSchemaEdge(
    val directoryName: String,
    val source: GeneratedKodexSchemaSource,
    val target: GeneratedKodexSemVer,
)

internal object GeneratedKodexPersistenceVersions {
    val applicationVersion: GeneratedKodexSemVer =
        GeneratedKodexSemVer(${applicationVersion.major}, ${applicationVersion.minor}, ${applicationVersion.patch})

    val schemaEdgeChain: List<GeneratedKodexSchemaEdge> = Collections.unmodifiableList(
        listOf(
$chainEntries
        ),
    )

    val schemaVersion: GeneratedKodexSemVer
        get() = schemaEdgeChain.last().target

    val directSchemaPredecessor: GeneratedKodexSchemaSource
        get() = schemaEdgeChain.last().source

    val applicationVersionCanonical: String
        get() = applicationVersion.canonical

    val schemaVersionCanonical: String
        get() = schemaVersion.canonical
}
""".trimStart()
}

@CacheableTask
abstract class GenerateKodexPersistenceVersions : DefaultTask() {
    @get:Input
    abstract val applicationVersion: Property<String>

    @get:Input
    abstract val trackedToEntryNames: ListProperty<String>

    @get:Input
    abstract val trackedToEntryDescriptors: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val edgeFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val kotlinOutputDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val resourceOutputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val appVersion = parseStrictKodexSemVer(applicationVersion.get(), "applicationVersion")

        val metaKinds = mutableMapOf<String, String>()
        val descriptorNames = mutableListOf<String>()
        for (descriptor in trackedToEntryDescriptors.get()) {
            when {
                descriptor.startsWith("meta:") -> {
                    val parts = descriptor.split(":", limit = 3)
                    require(parts.size == 3) { "Malformed maintenance meta descriptor: $descriptor" }
                    require(metaKinds.put(parts[1], parts[2]) == null) {
                        "Duplicate maintenance meta descriptor: ${parts[1]}"
                    }
                }
                descriptor.startsWith("to:") -> {
                    val parts = descriptor.split(":", limit = 4)
                    require(parts.size == 4) { "Malformed maintenance to-* descriptor: $descriptor" }
                    val entryKind = parts[1]
                    val edgeKind = parts[2]
                    val dirName = parts[3]
                    require(entryKind != "symlink") {
                        "Symlink is forbidden for structural edge entry: scripts/maintenance/$dirName"
                    }
                    require(entryKind == "dir") {
                        "scripts/maintenance/$dirName must be a regular directory, found $entryKind"
                    }
                    require(edgeKind != "symlink") {
                        "Symlink is forbidden for structural edge file: scripts/maintenance/$dirName/$EDGE_FILENAME"
                    }
                    require(edgeKind == "file") {
                        "Missing or invalid structural edge file: scripts/maintenance/$dirName/$EDGE_FILENAME ($edgeKind)"
                    }
                    descriptorNames.add(dirName)
                }
                else -> throw IllegalArgumentException("Unexpected tracked maintenance descriptor: $descriptor")
            }
        }

        require(metaKinds["version_txt"] == "file") {
            "version.txt must be a regular non-symlink file, found ${metaKinds["version_txt"]}"
        }
        require(metaKinds["scripts"] == "dir") {
            "scripts must be a regular non-symlink directory, found ${metaKinds["scripts"]}"
        }
        require(metaKinds["maintenance"] == "dir") {
            "scripts/maintenance must be a regular non-symlink directory, found ${metaKinds["maintenance"]}"
        }

        val sortedTrackedNames = trackedToEntryNames.get()
        require(sortedTrackedNames == sortedTrackedNames.sorted() && sortedTrackedNames.distinct().size == sortedTrackedNames.size) {
            "trackedToEntryNames must be a sorted, duplicate-free set of to-* entry names: $sortedTrackedNames"
        }
        require(descriptorNames == sortedTrackedNames) {
            "Conflicting tracked to-* inputs: trackedToEntryNames=$sortedTrackedNames vs descriptors=$descriptorNames"
        }
        require(sortedTrackedNames.isNotEmpty()) {
            "Structural edge chain under scripts/maintenance/to-* must not be empty"
        }

        val edgeFilesByDir = mutableMapOf<String, File>()
        for (file in edgeFiles.files) {
            val filePath = file.toPath()
            val parentFile = file.parentFile
            require(parentFile != null && file.name == EDGE_FILENAME) {
                "Unexpected edge input file: $file"
            }
            require(!Files.isSymbolicLink(parentFile.toPath())) {
                "Symlink is forbidden for structural edge directory: ${parentFile.name}"
            }
            require(!Files.isSymbolicLink(filePath) && Files.isRegularFile(filePath, LinkOption.NOFOLLOW_LINKS)) {
                "Structural edge file must be a regular non-symlink file: ${parentFile.name}/$EDGE_FILENAME"
            }
            val dirName = parentFile.name
            require(edgeFilesByDir.put(dirName, file) == null) {
                "Duplicate edge.sql input for directory '$dirName'"
            }
        }

        val expectedSet = sortedTrackedNames.toSet()
        require(edgeFilesByDir.keys == expectedSet) {
            val missing = (expectedSet - edgeFilesByDir.keys).sorted()
            val unexpected = (edgeFilesByDir.keys - expectedSet).sorted()
            "Tracked to-* entries and edge.sql inputs diverged (missing=$missing, unexpected=$unexpected)"
        }

        val parsedEdges = sortedTrackedNames.map { dirName ->
            val edgeFile = edgeFilesByDir.getValue(dirName)
            parseStrictEdgeSqlBytes(dirName, Files.readAllBytes(edgeFile.toPath()))
        }
        val orderedChain = validateStructuralEdgeChain(appVersion, parsedEdges)
        val terminalSchemaVersion = orderedChain[orderedChain.lastIndex].target

        val kotlinOutDir = kotlinOutputDirectory.get().asFile
        val resourceOutDir = resourceOutputDirectory.get().asFile
        val kotlinOutNorm = kotlinOutDir.toPath().toAbsolutePath().normalize()
        val resourceOutNorm = resourceOutDir.toPath().toAbsolutePath().normalize()
        require(
            kotlinOutNorm != resourceOutNorm &&
                !kotlinOutNorm.startsWith(resourceOutNorm) &&
                !resourceOutNorm.startsWith(kotlinOutNorm),
        ) {
            "kotlinOutputDirectory ($kotlinOutNorm) and resourceOutputDirectory ($resourceOutNorm) must be disjoint"
        }

        if (kotlinOutDir.exists()) {
            check(kotlinOutDir.deleteRecursively()) { "Failed to clean $kotlinOutDir" }
        }
        check(kotlinOutDir.mkdirs() || kotlinOutDir.isDirectory) { "Failed to create $kotlinOutDir" }

        if (resourceOutDir.exists()) {
            check(resourceOutDir.deleteRecursively()) { "Failed to clean $resourceOutDir" }
        }
        check(resourceOutDir.mkdirs() || resourceOutDir.isDirectory) { "Failed to create $resourceOutDir" }

        val generatedKotlinFile = File(kotlinOutDir, GENERATED_PERSISTENCE_VERSIONS_REL_PATH)
        check(generatedKotlinFile.parentFile.mkdirs() || generatedKotlinFile.parentFile.isDirectory) {
            "Failed to create ${generatedKotlinFile.parentFile}"
        }
        generatedKotlinFile.writeBytes(
            renderGeneratedPersistenceVersionsKotlin(appVersion, orderedChain).toByteArray(StandardCharsets.UTF_8),
        )

        val generatedResourceFile = File(resourceOutDir, POSTGRES_VERSION_RESOURCE_FILENAME)
        generatedResourceFile.writeBytes(
            "${terminalSchemaVersion.canonical}\n".toByteArray(StandardCharsets.US_ASCII),
        )
    }
}
