package io.github.stream29.kodex.app.cloudbackend

import com.sun.security.auth.module.UnixSystem
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import java.io.IOException
import java.net.Inet6Address
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.ArrayDeque
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val MaxSmtpConfigBytes: Int = 16 * 1024
private const val MaxSmtpSymlinkHops: Int = 16
private const val MaxSmtpHostLength: Int = 253
private const val MaxSmtpAddressLength: Int = 254
private const val MaxSmtpUsernameLength: Int = 1024
private const val MaxSmtpPasswordLength: Int = 4096
private const val SmtpMacKeyBytes: Int = 32
private const val SmtpMacKeyBase64Length: Int = 44

private const val UnixAttrQuery: String =
    "unix:uid,gid,mode,isRegularFile,isSymbolicLink,isDirectory,size,fileKey"
private const val ModePermAndSpecialMask: Int = 0xFFF // octal 07777
private const val ModeOwnerRead: Int = 0x100 // octal 0400
private const val ModeOwnerReadWrite: Int = 0x180 // octal 0600
private const val ModeOwnerGroupRead: Int = 0x120 // octal 0440
private const val ModeGroupWrite: Int = 0x010 // octal 0020
private const val ModeOthersWrite: Int = 0x002 // octal 0002

private val SmtpHostLabel: Regex = Regex("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
private val SmtpConfigJson: Json = Json {
    ignoreUnknownKeys = false
    isLenient = false
}

/** Instance-level SMTP credentials and verification-code HMAC key loaded from a protected JSON file. */
internal class SmtpConfig(
    val host: String,
    val port: Int,
    val from: String,
    val username: String,
    val password: String,
    val macKey: ByteArray,
) {
    init {
        require(isValidSmtpHost(host)) { "SMTP host is invalid." }
        require(port in 1..65535) { "SMTP port must be in 1..65535." }
        require(isValidSmtpFrom(from)) { "SMTP sender address is invalid." }
        require(isValidSmtpSecretText(username, maxLength = MaxSmtpUsernameLength)) {
            "SMTP username is invalid."
        }
        require(isValidSmtpSecretText(password, maxLength = MaxSmtpPasswordLength)) {
            "SMTP password is invalid."
        }
        require(macKey.size == SmtpMacKeyBytes && macKey.any { it != 0.toByte() }) {
            "SMTP MAC key must be a non-zero 32-byte key."
        }
    }

    override fun toString(): String = "SmtpConfig(<redacted>)"
}

@Serializable
private data class SmtpConfigFile(
    val host: String,
    val port: Int,
    val from: String,
    val username: String,
    val password: String,
    val macKey: String,
)

private data class UnixFileSnapshot(
    val uid: Long,
    val gid: Long,
    val mode: Int,
    val isRegularFile: Boolean,
    val isSymbolicLink: Boolean,
    val isDirectory: Boolean,
    val size: Long,
    val fileKey: Any?,
)

private data class ResolvedSmtpFile(
    val path: Path,
    val fileAttrs: UnixFileSnapshot,
    val directoryAttrs: List<UnixFileSnapshot>,
)

/**
 * Loads and validates an SMTP configuration JSON file inside its mount directory.
 * Allows projected symlinks (such as Kubernetes Secret mounts) only when every hop resolves
 * within that directory and the target is a regular file with mode `0400`/`0600` owned by the
 * service account or `0440` owned by `root` with a non-root group of this process.
 */
internal fun loadSmtpConfig(path: String): SmtpConfig {
    if (path.isBlank() || path.any { it <= '\u001F' || it == '\u007F' || it in '\u0080'..'\u009F' }) {
        throw IllegalArgumentException("SMTP configuration path is invalid.")
    }
    val requestedPath = try {
        Path.of(path).toAbsolutePath().normalize()
    } catch (_: InvalidPathException) {
        throw IllegalArgumentException("SMTP configuration path is invalid.")
    }
    val requestedParent = requestedPath.parent
        ?: throw IllegalArgumentException("SMTP configuration path must have a parent directory.")
    val fileName = requestedPath.fileName?.toString()
        ?: throw IllegalArgumentException("SMTP configuration path must name a file.")
    val mountDir = try {
        requestedParent.toRealPath()
    } catch (_: IOException) {
        throw IllegalArgumentException("SMTP configuration directory could not be resolved.")
    }

    val processIdentity = UnixSystem()
    val processUid = processIdentity.uid
    val processGid = processIdentity.gid
    val processGroups = processIdentity.groups?.toSet().orEmpty()

    val resolved = resolveContainedRegularFile(mountDir, fileName)
    validateFileOwnershipAndMode(resolved.fileAttrs, processUid, processGid, processGroups)
    for (dirAttrs in resolved.directoryAttrs) {
        validateDirectoryOwnershipAndMode(
            attrs = dirAttrs,
            fileGid = resolved.fileAttrs.gid,
            processUid = processUid,
            processGid = processGid,
            processGroups = processGroups,
        )
    }

    val bytes = readBoundedRegularFile(resolved.path, resolved.fileAttrs)
    val text = try {
        decodeStrictUtf8(bytes)
    } finally {
        bytes.fill(0)
    }
    val decoded = try {
        SmtpConfigJson.decodeFromString(SmtpConfigFile.serializer(), text)
    } catch (_: SerializationException) {
        throw IllegalArgumentException("SMTP configuration JSON is invalid.")
    }
    val macKey = decodeMacKey(decoded.macKey)
    return try {
        SmtpConfig(
            host = decoded.host,
            port = decoded.port,
            from = decoded.from,
            username = decoded.username,
            password = decoded.password,
            macKey = macKey,
        )
    } catch (failure: IllegalArgumentException) {
        macKey.fill(0)
        throw failure
    }
}

private fun resolveContainedRegularFile(mountDir: Path, entryName: String): ResolvedSmtpFile {
    val directoryAttrs = mutableListOf(readUnixSnapshot(mountDir))
    if (!directoryAttrs.first().isDirectory) {
        throw IllegalArgumentException("SMTP configuration parent path is not a directory.")
    }
    val queue = ArrayDeque<String>().apply { addLast(entryName) }
    var cursor = mountDir
    var hops = 0
    while (queue.isNotEmpty()) {
        val segment = queue.removeFirst()
        if (segment.isEmpty() || segment == ".") continue
        if (segment == "..") {
            cursor = cursor.parent
                ?: throw IllegalArgumentException("SMTP configuration symlink escapes trusted directory.")
            if (!cursor.startsWith(mountDir)) {
                throw IllegalArgumentException("SMTP configuration symlink escapes trusted directory.")
            }
            continue
        }
        val candidate = cursor.resolve(segment)
        if (!candidate.startsWith(mountDir)) {
            throw IllegalArgumentException("SMTP configuration path escapes trusted directory.")
        }
        val snapshot = readUnixSnapshot(candidate)
        if (snapshot.isSymbolicLink) {
            if (++hops > MaxSmtpSymlinkHops) {
                throw IllegalArgumentException("SMTP configuration symlink chain is too deep.")
            }
            val target = try {
                Files.readSymbolicLink(candidate)
            } catch (_: IOException) {
                throw IllegalArgumentException("SMTP configuration symlink could not be read.")
            }
            if (target.isAbsolute) {
                val normalizedTarget = target.normalize()
                if (!normalizedTarget.startsWith(mountDir)) {
                    throw IllegalArgumentException("SMTP configuration symlink escapes trusted directory.")
                }
                val relative = mountDir.relativize(normalizedTarget)
                cursor = mountDir
                prependSegments(queue, relative)
            } else {
                prependSegments(queue, target)
            }
            continue
        }
        if (queue.isNotEmpty()) {
            if (!snapshot.isDirectory) {
                throw IllegalArgumentException("SMTP configuration intermediate path is not a directory.")
            }
            directoryAttrs.add(snapshot)
            cursor = candidate
            continue
        }
        if (!snapshot.isRegularFile) {
            throw IllegalArgumentException("SMTP configuration target must be a regular file.")
        }
        return ResolvedSmtpFile(
            path = candidate,
            fileAttrs = snapshot,
            directoryAttrs = directoryAttrs,
        )
    }
    throw IllegalArgumentException("SMTP configuration path does not resolve to a regular file.")
}

private fun prependSegments(queue: ArrayDeque<String>, path: Path) {
    for (index in path.nameCount - 1 downTo 0) {
        queue.addFirst(path.getName(index).toString())
    }
}

private fun readUnixSnapshot(path: Path): UnixFileSnapshot {
    val attrs = try {
        Files.readAttributes(path, UnixAttrQuery, LinkOption.NOFOLLOW_LINKS)
    } catch (_: UnsupportedOperationException) {
        throw IllegalStateException("SMTP configuration file permissions cannot be verified on this filesystem.")
    } catch (_: IOException) {
        throw IllegalArgumentException("SMTP configuration file could not be accessed.")
    }
    val uid = (attrs["uid"] as? Number)?.toLong()
        ?: throw IllegalStateException("SMTP configuration file owner cannot be verified.")
    val gid = (attrs["gid"] as? Number)?.toLong()
        ?: throw IllegalStateException("SMTP configuration file group cannot be verified.")
    val mode = (attrs["mode"] as? Number)?.toInt()
        ?: throw IllegalStateException("SMTP configuration file mode cannot be verified.")
    val size = (attrs["size"] as? Number)?.toLong() ?: -1L
    return UnixFileSnapshot(
        uid = uid,
        gid = gid,
        mode = mode,
        isRegularFile = attrs["isRegularFile"] == true,
        isSymbolicLink = attrs["isSymbolicLink"] == true,
        isDirectory = attrs["isDirectory"] == true,
        size = size,
        fileKey = attrs["fileKey"],
    )
}

private fun validateFileOwnershipAndMode(
    attrs: UnixFileSnapshot,
    processUid: Long,
    processGid: Long,
    processGroups: Set<Long>,
) {
    val perm = attrs.mode and ModePermAndSpecialMask
    val serviceAccountOwned = attrs.uid == processUid &&
        (perm == ModeOwnerRead || perm == ModeOwnerReadWrite)
    val k3sProjectedSecret = attrs.uid == 0L &&
        attrs.gid != 0L &&
        (attrs.gid == processGid || attrs.gid in processGroups) &&
        perm == ModeOwnerGroupRead
    if (!serviceAccountOwned && !k3sProjectedSecret) {
        throw IllegalArgumentException("SMTP configuration file ownership or permissions are not allowed.")
    }
}

private fun validateDirectoryOwnershipAndMode(
    attrs: UnixFileSnapshot,
    fileGid: Long,
    processUid: Long,
    processGid: Long,
    processGroups: Set<Long>,
) {
    if (!attrs.isDirectory) {
        throw IllegalArgumentException("SMTP configuration parent path is not a directory.")
    }
    if (attrs.uid != 0L && attrs.uid != processUid) {
        throw IllegalArgumentException("SMTP configuration directory owner is not trusted.")
    }
    if ((attrs.mode and ModeOthersWrite) != 0) {
        throw IllegalArgumentException("SMTP configuration directory must not be world-writable.")
    }
    if ((attrs.mode and ModeGroupWrite) != 0) {
        val trustedGroup = attrs.gid == 0L ||
            attrs.gid == fileGid ||
            attrs.gid == processGid ||
            attrs.gid in processGroups
        if (!trustedGroup) {
            throw IllegalArgumentException("SMTP configuration directory group permissions are not trusted.")
        }
    }
}

private fun readBoundedRegularFile(path: Path, expected: UnixFileSnapshot): ByteArray {
    if (expected.fileKey == null) {
        throw IllegalStateException("SMTP configuration file identity cannot be verified.")
    }
    if (expected.size !in 1L..MaxSmtpConfigBytes.toLong()) {
        throw IllegalArgumentException("SMTP configuration file size is invalid.")
    }
    val backing = ByteArray(MaxSmtpConfigBytes + 1)
    val buffer = ByteBuffer.wrap(backing)
    try {
        Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val current = readUnixSnapshot(path)
            if (!current.isRegularFile ||
                current.fileKey != expected.fileKey ||
                current.uid != expected.uid ||
                current.gid != expected.gid ||
                current.mode != expected.mode
            ) {
                throw IllegalArgumentException("SMTP configuration file changed during load.")
            }
            if (channel.size() !in 1L..MaxSmtpConfigBytes.toLong()) {
                throw IllegalArgumentException("SMTP configuration file size is invalid.")
            }
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) break
            }
        }
        val count = buffer.position()
        if (count == 0 || count > MaxSmtpConfigBytes) {
            throw IllegalArgumentException("SMTP configuration file size is invalid.")
        }
        return backing.copyOf(count)
    } catch (_: IOException) {
        throw IllegalArgumentException("SMTP configuration file could not be read.")
    } finally {
        backing.fill(0)
    }
}

private fun decodeStrictUtf8(bytes: ByteArray): String {
    return try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("SMTP configuration file is not valid UTF-8.")
    }
}

private fun decodeMacKey(raw: String): ByteArray {
    if (raw.length != SmtpMacKeyBase64Length || raw.any { it !in '!'..'~' }) {
        throw IllegalArgumentException("SMTP configuration macKey must be canonical standard Base64 for 32 bytes.")
    }
    val decoded = try {
        Base64.getDecoder().decode(raw)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("SMTP configuration macKey must be valid standard Base64.")
    }
    if (decoded.size != SmtpMacKeyBytes || Base64.getEncoder().encodeToString(decoded) != raw) {
        decoded.fill(0)
        throw IllegalArgumentException("SMTP configuration macKey must be canonical standard Base64 for 32 bytes.")
    }
    if (decoded.all { it == 0.toByte() }) {
        decoded.fill(0)
        throw IllegalArgumentException("SMTP configuration macKey must not be all zeroes.")
    }
    return decoded
}

private fun isValidSmtpHost(host: String): Boolean {
    if (host.isEmpty() || host.length > MaxSmtpHostLength) return false
    if (host.any { it !in '!'..'~' }) return false
    if (':' in host) {
        return host.none { it == '[' || it == ']' || it == '%' } &&
            runCatching { Inet6Address.ofLiteral(host) }.isSuccess
    }
    return host.split('.').all(SmtpHostLabel::matches)
}

private fun isValidSmtpFrom(from: String): Boolean =
    from.length in 1..MaxSmtpAddressLength &&
        from.all { it in '!'..'~' } &&
        parseLoginIdentity(from) is LoginIdentity.Email

private fun isValidSmtpSecretText(value: String, maxLength: Int): Boolean =
    value.length in 1..maxLength &&
        value.isNotBlank() &&
        value.none { it <= '\u001F' || it == '\u007F' || it in '\u0080'..'\u009F' }
