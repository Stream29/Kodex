import java.nio.charset.StandardCharsets
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

internal data class KodexSemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<KodexSemVer> {
    init {
        require(major >= 0) { "major must be non-negative: $major" }
        require(minor >= 0) { "minor must be non-negative: $minor" }
        require(patch >= 0) { "patch must be non-negative: $patch" }
    }

    val canonical: String
        get() = "$major.$minor.$patch"

    override fun compareTo(other: KodexSemVer): Int {
        val majorCmp = major.compareTo(other.major)
        if (majorCmp != 0) return majorCmp
        val minorCmp = minor.compareTo(other.minor)
        if (minorCmp != 0) return minorCmp
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = canonical
}

internal fun parseStrictKodexSemVerBytes(
    bytes: ByteArray,
    allowSingleTrailingLf: Boolean,
    sourceLabel: String,
): KodexSemVer {
    require(bytes.isNotEmpty()) { "$sourceLabel must not be empty" }

    val endExclusive = if (allowSingleTrailingLf && bytes[bytes.lastIndex] == 0x0A.toByte()) {
        bytes.size - 1
    } else {
        bytes.size
    }
    require(endExclusive > 0) {
        "$sourceLabel must contain a strict ASCII three-part version (major.minor.patch)"
    }

    val segments = IntArray(3)
    var segmentIndex = 0
    var segmentLength = 0
    var firstDigit = -1
    var accumulator = 0L

    for (index in 0 until endExclusive) {
        val value = bytes[index].toInt() and 0xFF
        if (value == 0x2E) {
            require(segmentLength > 0) {
                "$sourceLabel has an empty numeric segment at byte index $index"
            }
            require(segmentIndex < 2) {
                "$sourceLabel must contain exactly three dot-separated ASCII segments"
            }
            segments[segmentIndex] = accumulator.toInt()
            segmentIndex += 1
            segmentLength = 0
            firstDigit = -1
            accumulator = 0L
        } else if (value in 0x30..0x39) {
            val digit = value - 0x30
            if (segmentLength == 0) {
                firstDigit = digit
            } else {
                require(firstDigit != 0) {
                    "$sourceLabel must not have leading zeros in segment ${segmentIndex + 1}"
                }
            }
            accumulator = accumulator * 10L + digit.toLong()
            require(accumulator <= Int.MAX_VALUE.toLong()) {
                "$sourceLabel segment ${segmentIndex + 1} overflows Int32 (0..${Int.MAX_VALUE})"
            }
            segmentLength += 1
        } else {
            throw IllegalArgumentException(
                "$sourceLabel contains illegal byte 0x${value.toString(16).padStart(2, '0')} at index $index; " +
                    "expected strict ASCII major.minor.patch without BOM, CR, whitespace, prefix, or suffix",
            )
        }
    }

    require(segmentLength > 0 && segmentIndex == 2) {
        "$sourceLabel must contain exactly three dot-separated ASCII segments (major.minor.patch)"
    }
    segments[2] = accumulator.toInt()
    return KodexSemVer(segments[0], segments[1], segments[2])
}

internal fun parseStrictKodexSemVer(value: String, sourceLabel: String): KodexSemVer =
    parseStrictKodexSemVerBytes(
        bytes = value.toByteArray(StandardCharsets.UTF_8),
        allowSingleTrailingLf = false,
        sourceLabel = sourceLabel,
    )

val Project.kodexReleaseVersion: Provider<String>
    get() = providers.fileContents(layout.settingsDirectory.file("version.txt")).asBytes.map { bytes ->
        parseStrictKodexSemVerBytes(
            bytes = bytes,
            allowSingleTrailingLf = true,
            sourceLabel = "version.txt",
        ).canonical
    }

@CacheableTask
abstract class GenerateKodexVersion : DefaultTask() {
    @get:Input
    abstract val applicationVersion: Property<String>

    @get:Input
    abstract val packageName: Property<String>

    init {
        packageName.convention("io.github.stream29.kodex.app.migration")
    }

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val version = parseStrictKodexSemVer(applicationVersion.get(), "applicationVersion").canonical
        val outFile = outputFile.get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeBytes(
            (
                """
                package ${packageName.get()}

                internal const val GeneratedKodexApplicationVersion: String = "$version"
                """.trimIndent() + "\n"
            ).toByteArray(StandardCharsets.UTF_8),
        )
    }
}
