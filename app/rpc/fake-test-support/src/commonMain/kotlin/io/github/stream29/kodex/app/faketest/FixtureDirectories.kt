package io.github.stream29.kodex.app.faketest

import kotlinx.io.files.Path

internal interface FixtureDirectories {
    fun temporaryPath(name: String): Path
    fun createDirectories(path: Path)
    fun resolve(path: Path): Path
    fun exists(path: Path): Boolean
    fun isDirectory(path: Path): Boolean
    fun listDirectories(path: Path): List<Path>
    fun deleteTree(path: Path)
}

internal expect val fixtureDirectories: FixtureDirectories
