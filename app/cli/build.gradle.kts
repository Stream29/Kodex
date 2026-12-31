import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.gradle.api.Action
import org.gradle.api.Task
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.Family

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-cli-executable")
    alias(libs.plugins.kotlin.serialization)
}

val releaseVersion = kodexReleaseVersion

val generateCliVersion = tasks.register<GenerateKodexVersion>("generateCliVersion") {
    applicationVersion.set(releaseVersion)
    packageName.set("io.github.stream29.kodex.cli.app")
    outputFile.set(layout.buildDirectory.file("generated/version/CliVersion.kt"))
}

private class StampWindowsReleaseIdentityAction(
    private val executableFile: Provider<File>,
    private val releaseVersion: Provider<String>,
) : Action<Task> {
    override fun execute(task: Task) {
        val exe = executableFile.get()
        check(exe.isFile) { "Windows executable not found for .kdxrel stamping: $exe" }
        val version = releaseVersion.get().trim()
        require(version.matches(Regex("[0-9A-Za-z._:-]{1,48}"))) {
            "Release version '$version' is not valid for .kdxrel release identity."
        }
        val bytes = exe.readBytes()
        stampPe32PlusKdxrel(bytes, version, exe)
        val tmp = File(exe.parentFile, "${exe.name}.kdxrel.tmp")
        try {
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), exe.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun stampPe32PlusKdxrel(bytes: ByteArray, version: String, exe: File) {
        check(bytes.size >= 0x40 + 4 + 20 + 112) { "File too small to be a PE32+ executable: $exe" }
        check(bytes[0] == 0x4D.toByte() && bytes[1] == 0x5A.toByte()) { "Missing MZ DOS signature: $exe" }
        val peOffLong = readU32Le(bytes, 0x3C)
        check(peOffLong in 0x40L..0x100000L && peOffLong + 4L + 20L + 112L <= bytes.size.toLong()) {
            "Invalid PE header offset ($peOffLong): $exe"
        }
        val peOff = peOffLong.toInt()
        check(readU32Le(bytes, peOff) == 0x00004550L) { "Missing PE signature: $exe" }
        val fileHdrOff = peOff + 4
        val machine = readU16Le(bytes, fileHdrOff)
        val numSections = readU16Le(bytes, fileHdrOff + 2)
        val timeDateStampOff = fileHdrOff + 4
        val optSize = readU16Le(bytes, fileHdrOff + 16)
        val characteristics = readU16Le(bytes, fileHdrOff + 18)
        check(machine == 0x8664 && (characteristics and 0x0002) != 0 && (characteristics and 0x2000) == 0) {
            "Expected AMD64 non-DLL PE32+ executable: $exe"
        }
        check(numSections in 1..256 && optSize >= 112) {
            "Unexpected PE section count ($numSections) or optional header size ($optSize): $exe"
        }
        val optOff = fileHdrOff + 20
        check(readU16Le(bytes, optOff) == 0x020B) { "Expected PE32+ optional header magic 0x020B: $exe" }
        val checkSumOff = optOff + 64
        val sectionsOffLong = optOff.toLong() + optSize.toLong()
        val sectionsBytesLong = numSections.toLong() * 40L
        check(sectionsOffLong + sectionsBytesLong <= bytes.size.toLong()) {
            "PE section table exceeds file bounds: $exe"
        }

        val targetSectionName = ".kdxrel\u0000".encodeToByteArray()
        var foundOff = -1
        for (i in 0 until numSections) {
            val secOff = (sectionsOffLong + i.toLong() * 40L).toInt()
            var nameMatches = true
            for (j in 0 until 8) {
                if (bytes[secOff + j] != targetSectionName[j]) {
                    nameMatches = false
                    break
                }
            }
            if (nameMatches) {
                check(foundOff < 0) { "Duplicate .kdxrel sections in Windows executable: $exe" }
                foundOff = secOff
            }
        }
        check(foundOff >= 0) { "Missing required .kdxrel section in Windows executable: $exe" }

        val virtualSize = readU32Le(bytes, foundOff + 8)
        val rawSize = readU32Le(bytes, foundOff + 16)
        val rawOffLong = readU32Le(bytes, foundOff + 20)
        val secChars = readU32Le(bytes, foundOff + 36)
        check((secChars and 0x40000000L) != 0L && (secChars and 0x80000000L) == 0L) {
            "Section .kdxrel must be read-only (characteristics=0x${secChars.toString(16)}): $exe"
        }
        check(virtualSize in 144L..4096L && rawSize >= 144L && rawOffLong > 0L && rawOffLong + rawSize <= bytes.size.toLong()) {
            "Invalid .kdxrel section bounds (vsize=$virtualSize rawSize=$rawSize rawOff=$rawOffLong): $exe"
        }
        val rawOff = rawOffLong.toInt()
        val checkLen = minOf(virtualSize, rawSize).toInt()
        val placeholderMagic = "KDXPLACE".encodeToByteArray()
        for (i in 0 until 8) {
            check(bytes[rawOff + i] == placeholderMagic[i]) {
                "Section .kdxrel does not contain expected unstamped KDXPLACE placeholder: $exe"
            }
        }
        check(readU32Le(bytes, rawOff + 8) == 0L && readU32Le(bytes, rawOff + 12) == 0L) {
            "Section .kdxrel placeholder header fields must be zero before stamping: $exe"
        }
        for (i in 16 until checkLen) {
            check(bytes[rawOff + i] == 0.toByte()) {
                "Section .kdxrel placeholder contains non-zero data at offset $i: $exe"
            }
        }

        // Compute deterministic content-derived release identity excluding TimeDateStamp, CheckSum, and .kdxrel slot.
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("kodex-win-kdxrel-v1\u0000".encodeToByteArray())
        digest.update(version.encodeToByteArray())
        digest.update(0.toByte())
        val excludedRanges = listOf(
            timeDateStampOff until (timeDateStampOff + 4),
            checkSumOff until (checkSumOff + 4),
            rawOff until (rawOff + 144),
        ).sortedBy { it.first }
        var cursor = 0
        for (range in excludedRanges) {
            check(range.first >= cursor) { "Overlapping PE excluded header/section ranges: $exe" }
            if (range.first > cursor) {
                digest.update(bytes, cursor, range.first - cursor)
            }
            digest.update(ByteArray(range.last - range.first + 1))
            cursor = range.last + 1
        }
        if (cursor < bytes.size) {
            digest.update(bytes, cursor, bytes.size - cursor)
        }
        val digestHex = toLowerHex(digest.digest())
        val releaseId = "v1:$version:$digestHex"
        val releaseIdBytes = releaseId.encodeToByteArray()
        check(releaseIdBytes.size in 16..127) {
            "Derived .kdxrel release identity length out of range (${releaseIdBytes.size}): $exe"
        }

        val stampedMagic = "KDXRELID".encodeToByteArray()
        stampedMagic.copyInto(bytes, destinationOffset = rawOff)
        writeU32Le(bytes, rawOff + 8, 1L)
        writeU32Le(bytes, rawOff + 12, releaseIdBytes.size.toLong())
        releaseIdBytes.copyInto(bytes, destinationOffset = rawOff + 16)
        for (i in (16 + releaseIdBytes.size) until 144) {
            bytes[rawOff + i] = 0
        }

        val originalCheckSum = readU32Le(bytes, checkSumOff)
        if (originalCheckSum != 0L) {
            writeU32Le(bytes, checkSumOff, computePeCheckSum(bytes, checkSumOff))
        }

        // Self-verify stamped record layout matches kodex_win_validate_release_id_buffer.
        for (i in 0 until 8) {
            check(bytes[rawOff + i] == stampedMagic[i]) { "Post-stamp .kdxrel magic check failed: $exe" }
        }
        check(readU32Le(bytes, rawOff + 8) == 1L && readU32Le(bytes, rawOff + 12) == releaseIdBytes.size.toLong()) {
            "Post-stamp .kdxrel header verification failed: $exe"
        }
    }

    private fun computePeCheckSum(bytes: ByteArray, checkSumOff: Int): Long {
        var sum = 0L
        var i = 0
        while (i < bytes.size) {
            val lo = if (i in checkSumOff until (checkSumOff + 4)) 0 else (bytes[i].toInt() and 0xFF)
            val hi = if (i + 1 < bytes.size && (i + 1) !in checkSumOff until (checkSumOff + 4)) {
                bytes[i + 1].toInt() and 0xFF
            } else {
                0
            }
            sum += (lo or (hi shl 8)).toLong()
            sum = (sum and 0xFFFFL) + (sum ushr 16)
            i += 2
        }
        sum = (sum and 0xFFFFL) + (sum ushr 16)
        sum = (sum and 0xFFFFL) + (sum ushr 16)
        return (sum + bytes.size.toLong()) and 0xFFFFFFFFL
    }

    private fun readU16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    private fun writeU32Le(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value and 0xFFL).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun toLowerHex(data: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(data.size * 2)
        for (i in data.indices) {
            val b = data[i].toInt() and 0xFF
            out[i * 2] = hex[b ushr 4]
            out[i * 2 + 1] = hex[b and 0x0F]
        }
        return out.concatToString()
    }
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("loginTerminal") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/login_terminal.def"))
            val include = project.layout.settingsDirectory.dir("app/native/include").asFile
            includeDirs(include)
            compilerOpts("-I${include.absolutePath}")
            if (konanTarget.family == Family.LINUX) compilerOpts("-D_GNU_SOURCE")
            if (konanTarget.family == Family.MINGW) compilerOpts("-D_WIN32_WINNT=0x0600")
        }
        if (konanTarget.family == Family.MINGW) {
            binaries.withType<Executable>().configureEach {
                linkTaskProvider.configure {
                    inputs.property("kodexWindowsReleaseVersion", releaseVersion)
                    inputs.property("kodexWindowsReleaseStampSchema", "kdxrel-v1")
                    doLast(
                        StampWindowsReleaseIdentityAction(
                            executableFile = outputFile,
                            releaseVersion = releaseVersion,
                        ),
                    )
                }
            }
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(libs.kotlinx.serialization.core)
        }
        commonMain.dependencies {
            implementation(libs.clikt.core)
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(project(":app-daemon"))
            implementation(project(":auth-contract"))
            implementation(project(":frontend-rpc"))
            implementation(project(":rpc-protocol"))
            implementation(project(":app-tui-host"))
            implementation(project(":cli-contract"))
            implementation(project(":cli-usage"))
            implementation(project(":environment-protocol"))
            implementation(project(":mcp-contract"))
            implementation(project(":rpc-client"))
            implementation(project(":rpc-routes"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
        }
        commonMain {
            kotlin.srcDir(generateCliVersion.map { it.outputFile.get().asFile.parentFile })
        }
    }
}

publishNativeReleaseExecutables(kotlin)
