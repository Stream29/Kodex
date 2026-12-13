package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileStat
import io.github.stream29.kodex.env.protocol.FileKind
import java.security.MessageDigest
import java.util.HexFormat

internal const val FixtureKodexHome = "/fixture/.kodex"

internal fun fixtureDirectoryStat(path: String): FileStat =
    FileStat(true, path, FileKind.Directory, isSymlink = false, readable = true)

internal fun fixtureMissingStat(path: String, nearest: String? = null): FileStat =
    FileStat(false, path, FileKind.Other, isSymlink = false, readable = false, nearestExistingAncestor = nearest)

internal fun fixtureFileStat(path: String, size: Long): FileStat =
    FileStat(true, path, FileKind.File, sizeBytes = size, isSymlink = false, readable = true)

internal fun fixtureSha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
