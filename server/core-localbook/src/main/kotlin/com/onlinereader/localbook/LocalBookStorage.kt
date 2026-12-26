package com.onlinereader.localbook

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

data class StoredBookFile(
    val storedFilename: String,
    val absolutePath: Path,
    val sizeBytes: Long,
    val sha256: String,
    val extension: String,
)

/**
 * Stores validated local books under UUID filenames so user-provided names never touch the filesystem path.
 */
class LocalBookStorage(
    private val rootDir: Path,
) {
    private val allowedExtensions = setOf("txt", "epub")

    init {
        Files.createDirectories(rootDir)
    }

    fun storeValidatedTempFile(tempFile: Path, extension: String): StoredBookFile {
        val ext = extension.lowercase().trimStart('.')
        if (ext !in allowedExtensions) {
            throw BookValidationException("Unsupported local book extension: .$ext")
        }

        val sha256 = computeSha256(tempFile)
        val size = Files.size(tempFile)
        val storedName = "${UUID.randomUUID()}.$ext"
        val dest = resolveSafe(storedName)

        Files.move(tempFile, dest, StandardCopyOption.REPLACE_EXISTING)
        return StoredBookFile(
            storedFilename = storedName,
            absolutePath = dest,
            sizeBytes = size,
            sha256 = sha256,
            extension = ext,
        )
    }

    fun resolveSafe(storedFilename: String): Path {
        if (!Regex("^[a-f0-9\\-]{36}\\.(txt|epub)$").matches(storedFilename)) {
            throw BookValidationException("Invalid stored filename token")
        }
        val normalizedRoot = rootDir.toAbsolutePath().normalize()
        val candidate = normalizedRoot.resolve(storedFilename).normalize()
        if (!candidate.startsWith(normalizedRoot)) {
            throw BookValidationException("Path traversal detected")
        }
        return candidate
    }

    private fun computeSha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        Files.newInputStream(path).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
