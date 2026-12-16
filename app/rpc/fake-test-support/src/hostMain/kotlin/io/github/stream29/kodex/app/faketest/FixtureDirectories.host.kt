package io.github.stream29.kodex.app.faketest

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory

internal actual val fixtureDirectories: FixtureDirectories = object : FixtureDirectories {
    override fun temporaryPath(name: String): Path = Path(SystemTemporaryDirectory, name)
    override fun createDirectories(path: Path) = SystemFileSystem.createDirectories(path)
    override fun resolve(path: Path): Path = SystemFileSystem.resolve(path)
    override fun exists(path: Path): Boolean = SystemFileSystem.exists(path)
    override fun isDirectory(path: Path): Boolean = SystemFileSystem.metadataOrNull(path)?.isDirectory == true
    override fun listDirectories(path: Path): List<Path> = SystemFileSystem.list(path).filter(::isDirectory)

    override fun deleteTree(path: Path) {
        val metadata = SystemFileSystem.metadataOrNull(path) ?: return
        if (metadata.isDirectory) SystemFileSystem.list(path).forEach(::deleteTree)
        SystemFileSystem.delete(path, mustExist = false)
    }
}
