package com.onlinereader.localbook

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

class BookValidationException(message: String) : IllegalArgumentException(message)

data class EpubValidationResult(
    val fileSizeBytes: Long,
    val entryCount: Int,
    val totalUncompressedBytes: Long,
    val mimetype: String,
)

/**
 * Strict EPUB upload validator:
 * - Verifies .epub extension, file size limit, and ZIP magic bytes (PK\x03\x04)
 * - Guards against Zip Slip (path traversal) and Zip Bomb (actual streamed byte counting,
 *   entry cap, total uncompressed cap, and high compression-ratio guard)
 * - Verifies required EPUB structure (`mimetype` and `META-INF/container.xml`)
 */
class EpubValidator(
    private val maxFileBytes: Long = 50L * 1024 * 1024,
    private val maxEntries: Int = 4_096,
    private val maxUncompressedBytes: Long = 200L * 1024 * 1024,
    private val maxCompressionRatio: Double = 100.0,
) {
    fun validate(originalFilename: String, file: Path): EpubValidationResult {
        if (!originalFilename.lowercase().endsWith(".epub")) {
            throw BookValidationException("Only .epub files are accepted for EPUB uploads")
        }
        if (!Files.isRegularFile(file)) {
            throw BookValidationException("Uploaded file does not exist")
        }

        val fileSize = Files.size(file)
        if (fileSize <= 0L) {
            throw BookValidationException("Uploaded EPUB file is empty")
        }
        if (fileSize > maxFileBytes) {
            throw BookValidationException("EPUB size ($fileSize bytes) exceeds limit ($maxFileBytes bytes)")
        }

        // Verify ZIP local file header magic bytes PK\x03\x04
        val header = ByteArray(4)
        Files.newInputStream(file).use { input ->
            val read = input.read(header)
            if (read < 4 ||
                header[0] != 0x50.toByte() ||
                header[1] != 0x4B.toByte() ||
                header[2] != 0x03.toByte() ||
                header[3] != 0x04.toByte()
            ) {
                throw BookValidationException("Invalid EPUB magic bytes (not a valid ZIP archive)")
            }
        }

        var entryCount = 0
        var totalUncompressed = 0L
        var mimetypeContent: String? = null
        var hasContainerXml = false
        val buffer = ByteArray(8192)

        ZipInputStream(Files.newInputStream(file)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > maxEntries) {
                    throw BookValidationException("EPUB archive exceeds maximum entry count ($maxEntries)")
                }

                val name = entry.name
                if (isUnsafeZipPath(name)) {
                    throw BookValidationException("Blocked unsafe ZIP entry path: $name")
                }

                if (name == "META-INF/container.xml") {
                    hasContainerXml = true
                }

                var entryBytes = 0L
                val captureMimetype = name == "mimetype"
                val mimetypeBuf = if (captureMimetype) StringBuilder() else null

                while (true) {
                    val read = zis.read(buffer)
                    if (read == -1) break
                    entryBytes += read
                    totalUncompressed += read
                    if (totalUncompressed > maxUncompressedBytes) {
                        throw BookValidationException(
                            "EPUB uncompressed size exceeds safety limit ($maxUncompressedBytes bytes)",
                        )
                    }
                    if (captureMimetype && mimetypeBuf != null && mimetypeBuf.length < 128) {
                        mimetypeBuf.append(String(buffer, 0, read, Charsets.US_ASCII))
                    }
                }

                if (captureMimetype && mimetypeBuf != null) {
                    mimetypeContent = mimetypeBuf.toString().trim()
                }

                // Check compression ratio against actual compressed size if archive is suspiciously small
                if (totalUncompressed > 1024 * 1024 && fileSize > 0L) {
                    val overallRatio = totalUncompressed.toDouble() / fileSize.toDouble()
                    if (overallRatio > maxCompressionRatio) {
                        throw BookValidationException(
                            "EPUB compression ratio (${"%.1f".format(overallRatio)}x) exceeds Zip Bomb limit (${maxCompressionRatio}x)",
                        )
                    }
                }

                zis.closeEntry()
            }
        }

        val verifiedMimetype = mimetypeContent
        if (verifiedMimetype != "application/epub+zip") {
            throw BookValidationException("Missing or invalid EPUB mimetype entry")
        }
        if (!hasContainerXml) {
            throw BookValidationException("Missing required META-INF/container.xml entry")
        }

        return EpubValidationResult(
            fileSizeBytes = fileSize,
            entryCount = entryCount,
            totalUncompressedBytes = totalUncompressed,
            mimetype = verifiedMimetype,
        )
    }

    private fun isUnsafeZipPath(entryName: String): Boolean {
        if (entryName.isBlank()) return true
        if (entryName.startsWith("/") || entryName.startsWith("\\")) return true
        if (entryName.contains(":")) return true
        val normalizedSegments = entryName.replace('\\', '/').split('/')
        return normalizedSegments.any { it == ".." }
    }
}
