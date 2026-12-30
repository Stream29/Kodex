package io.github.stream29.kodex.clientagent

import kotlinx.io.files.Path
import kotlinx.io.files.FileMetadata
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Path as NioPath

internal actual fun hostContextMetadataOrNull(path: Path, beforeRead: Boolean): FileMetadata? {
    val nioPath = NioPath.of(path.toString())
    return try {
        val attrs = Files.readAttributes(nioPath, BasicFileAttributes::class.java)
        FileMetadata(isDirectory = attrs.isDirectory, isRegularFile = attrs.isRegularFile, size = attrs.size())
    } catch (_: NoSuchFileException) {
        null
    } catch (_: NotDirectoryException) {
        null
    } catch (failure: AccessDeniedException) {
        throw failure
    } catch (failure: FileSystemException) {
        // Before a read, skip the directory probe: NotDirectoryException can also mean a regular-file leaf,
        // and a secondary lookup cannot supply missing-file evidence for the failed readAttributes call.
        if (beforeRead) throw failure
        // Unix NIO can report a non-directory ancestor as a generic stat failure. Opening the
        // directory exposes that condition as NotDirectoryException without parsing its message.
        try {
            Files.newDirectoryStream(nioPath).use { }
        } catch (_: NotDirectoryException) {
            return null
        } catch (_: NoSuchFileException) {
            return null
        } catch (other: FileSystemException) {
            failure.addSuppressed(other)
        }
        throw failure
    }
}
