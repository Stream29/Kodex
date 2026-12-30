package io.github.stream29.kodex.clientagent

import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path as NioPath
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.io.files.Path

private val darwin = System.getProperty("os.name").startsWith("Mac")
private val windows = System.getProperty("os.name").startsWith("Windows")

internal actual fun hostProcessPath(path: Path): Boolean {
    if (windows) return false
    var pending = NioPath.of(path.toString()).toAbsolutePath()
    for (depth in 0..40) {
        var current = checkNotNull(pending.root)
        var linked = false
        for ((index, part) in pending.withIndex()) {
            current = current.resolve(part).normalize()
            val name = current.fileName?.toString() ?: continue
            val parent = current.parent.toString()
            if (parent.equals("/dev", darwin) && listOf("fd", "stdin", "stdout", "stderr").any { name.equals(it, darwin) }) return true
            if (name.equals("fd", darwin) && current.getName(0).toString().equals("proc", darwin) &&
                (current.nameCount in 2..3 || current.nameCount == 5 && current.getName(2).toString().equals("task", darwin))) return true
            if (Files.isSymbolicLink(current)) {
                val target = current.parent.resolve(Files.readSymbolicLink(current))
                pending = if (index + 1 == pending.nameCount) target else target.resolve(pending.subpath(index + 1, pending.nameCount))
                linked = true
                break
            }
        }
        if (!linked) return false
    }
    throw IOException("Too many symbolic links: $path")
}

internal actual fun openHostRegular(path: Path, beforeRead: Boolean): RegularSource? {
    if (hostProcessPath(path)) descriptorRejected()
    val requested = NioPath.of(path.toString())
    val canonical = try {
        requested.toRealPath()
    } catch (_: NoSuchFileException) {
        return null
    } catch (failure: NotDirectoryException) {
        if (beforeRead) return null
        throw failure
    }
    // Only attribute/open evidence on the exact same path string may emit read-invalidation codes.
    val classifyRead = beforeRead && requested == canonical && requested.toString() == canonical.toString()
    val attrs = try {
        Files.readAttributes(canonical, BasicFileAttributes::class.java)
    } catch (failure: NoSuchFileException) {
        if (classifyRead) return null
        throw failure
    } catch (failure: NotDirectoryException) {
        if (classifyRead) return null
        throw failure
    }
    if (!attrs.isRegularFile) specialFileRejected(beforeRead = classifyRead)
    if (windows) return WindowsRegular.open(canonical, classifyRead)
    return PosixRegular.open(canonical, classifyRead)
}

// FileChannel.open cannot request O_NONBLOCK. Use the JDK 25 native linker so a swapped FIFO cannot hang the daemon.
private object PosixRegular {
    private val linker = Linker.nativeLinker()
    private val int = ValueLayout.JAVA_INT
    private val ptr = ValueLayout.ADDRESS
    private val long = ValueLayout.JAVA_LONG
    private fun call(name: String, result: ValueLayout, vararg args: ValueLayout) = linker.downcallHandle(
        linker.defaultLookup().find(name).orElseThrow(), FunctionDescriptor.of(result, *args),
    )
    private val openFd = call("open", int, ptr, int)
    private val closeFd = call("close", int, int)
    private val readFd = call("read", long, int, ptr, long)
    private val statFd = call("fstat", int, int, ptr)
    private val modeOffset = when {
        darwin -> 4L
        System.getProperty("os.arch") == "aarch64" -> 16L
        else -> 24L
    }

    fun open(path: NioPath, classifyRead: Boolean): RegularSource? {
        val identity = try {
            Files.readAttributes(path, "unix:dev,ino")
        } catch (failure: NoSuchFileException) {
            if (classifyRead) return null
            throw failure
        } catch (failure: NotDirectoryException) {
            if (classifyRead) return null
            throw failure
        }
        val flags = if (darwin) 0x01000104 else 0xA0800 // CLOEXEC | NOFOLLOW | NONBLOCK
        val arena = Arena.ofShared()
        var fd = -1
        try {
            fd = openFd.invoke(arena.allocateFrom(path.toString()), flags) as Int
            if (fd < 0) throw IOException("Could not open $path")
            val stat = arena.allocate(256, 8)
            if (statFd.invoke(fd, stat) as Int != 0) throw IOException("Could not inspect $path")
            val mode = stat.get(ValueLayout.JAVA_SHORT, modeOffset).toInt()
            if (mode and 0xf000 != 0x8000) specialFileRejected(beforeRead = classifyRead)
            val dev = if (darwin) stat.get(int, 0).toLong() else stat.get(long, 0)
            if (dev != (identity["dev"] as Number).toLong() ||
                stat.get(long, 8) != (identity["ino"] as Number).toLong()) specialFileRejected()
            val buffer = arena.allocate(65536)
            return object : RegularSource() {
                override fun read(bytes: ByteArray, count: Int): Int {
                    val n = (readFd.invoke(fd, buffer, count.toLong()) as Long).toInt()
                    if (n > 0) MemorySegment.copy(buffer, 0, MemorySegment.ofArray(bytes), 0, n.toLong())
                    return n
                }
                override suspend fun close() {
                    closeFd.invoke(fd)
                    arena.close()
                }
            }
        } catch (failure: Throwable) {
            if (fd >= 0) closeFd.invoke(fd)
            arena.close()
            throw failure
        }
    }
}

private object WindowsRegular {
    private val linker = Linker.nativeLinker()
    private val kernel = java.lang.foreign.SymbolLookup.libraryLookup("kernel32.dll", Arena.global())
    private val int = ValueLayout.JAVA_INT
    private val ptr = ValueLayout.ADDRESS
    private fun call(name: String, result: ValueLayout, vararg args: ValueLayout) = linker.downcallHandle(
        kernel.find(name).orElseThrow(), FunctionDescriptor.of(result, *args),
    )
    private val create = call("CreateFileW", ptr, ptr, int, int, ptr, int, int, ptr)
    private val type = call("GetFileType", int, ptr)
    private val info = call("GetFileInformationByHandle", int, ptr, ptr)
    private val readFile = call("ReadFile", int, ptr, ptr, int, ptr, ptr)
    private val closeHandle = call("CloseHandle", int, ptr)

    fun open(path: NioPath, classifyRead: Boolean): RegularSource {
        val arena = Arena.ofShared()
        val nil = MemorySegment.NULL
        var handle = nil
        try {
            val wide = arena.allocateFrom(path.toString(), Charsets.UTF_16LE)
            handle = create.invoke(wide, Int.MIN_VALUE, 7, nil, 3, 0x02000000, nil) as MemorySegment
            if (handle.address() == -1L) throw IOException("Could not open $path")
            val metadata = arena.allocate(64, 8)
            val fileType = type.invoke(handle) as Int
            if (fileType != 1) specialFileRejected(beforeRead = classifyRead && (fileType == 2 || fileType == 3))
            if (info.invoke(handle, metadata) as Int == 0) specialFileRejected()
            if (metadata.get(int, 0) and 16 != 0) specialFileRejected(beforeRead = classifyRead)
            val buffer = arena.allocate(65536)
            return object : RegularSource() {
                override fun read(bytes: ByteArray, count: Int): Int {
                    if (readFile.invoke(handle, buffer, count, metadata, nil) as Int == 0) return -1
                    val n = metadata.get(int, 0)
                    MemorySegment.copy(buffer, 0, MemorySegment.ofArray(bytes), 0, n.toLong())
                    return n
                }
                override suspend fun close() {
                    closeHandle.invoke(handle)
                    arena.close()
                }
            }
        } catch (failure: Throwable) {
            if (handle.address() != -1L && handle != nil) closeHandle.invoke(handle)
            arena.close()
            throw failure
        }
    }
}
