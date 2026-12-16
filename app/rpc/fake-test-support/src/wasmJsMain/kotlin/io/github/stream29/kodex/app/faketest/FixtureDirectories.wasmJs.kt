package io.github.stream29.kodex.app.faketest

import kotlinx.io.files.Path

// Browser fixtures share a directory namespace just as host fixtures share the temporary directory.
internal actual val fixtureDirectories: FixtureDirectories = object : FixtureDirectories {
    private val directories = mutableSetOf("/")

    override fun temporaryPath(name: String): Path = Path("/$name")

    private fun key(path: Path): String {
        val parts = mutableListOf<String>()
        for (part in path.toString().split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/", prefix = "/")
    }

    override fun createDirectories(path: Path) {
        var current = key(path)
        while (directories.add(current)) {
            current = current.substringBeforeLast('/').ifEmpty { "/" }
        }
    }

    override fun resolve(path: Path): Path {
        val absolute = key(path)
        require(absolute in directories) { "Missing fixture directory: $absolute" }
        return Path(absolute)
    }

    override fun exists(path: Path): Boolean = key(path) in directories
    override fun isDirectory(path: Path): Boolean = exists(path)

    override fun listDirectories(path: Path): List<Path> {
        val parent = key(path)
        return directories.filter { it != "/" && it.substringBeforeLast('/').ifEmpty { "/" } == parent }
            .map { Path(it) }
    }

    override fun deleteTree(path: Path) {
        val root = key(path)
        require(root != "/") { "Cannot delete the fixture filesystem root" }
        directories.removeAll { it == root || it.startsWith("$root/") }
    }
}
