package com.onlinereader.localbook

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

data class EpubValidationResult(
    val fileSizeBytes: Long,
    val entryCount: Int,
    val totalUncompressedBytes: Long,
    val mimetype: String,
    val maxSingleEntryBytesObserved: Long = 0L,
)

/**
 * Strict EPUB upload validator:
 * - Verifies .epub extension, file size limit, and ZIP magic bytes (PK\x03\x04)
 * - Guards against Zip Slip (rejects `..`, absolute paths, drive letters, backslashes, control chars,
 *   and duplicate normalized entry names)
 * - Guards against Zip Bomb (actual streamed byte counting, entry cap, single-entry byte cap,
 *   total uncompressed cap, and compression-ratio guard)
 * - Verifies required EPUB structure (`mimetype` == `application/epub+zip` and non-empty `META-INF/container.xml`)
 * - Never extracts archive contents to disk
 */
class EpubValidator(
    private val maxFileBytes: Long = 50L * 1024 * 1024,
    private val maxEntries: Int = 4_096,
    private val maxUncompressedBytes: Long = 200L * 1024 * 1024,
    private val maxCompressionRatio: Double = 100.0,
    private val maxSingleEntryBytes: Long = 50L * 1024 * 1024,
) {
    init {
        require(maxFileBytes > 0L) { "maxFileBytes must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxUncompressedBytes > 0L) { "maxUncompressedBytes must be positive" }
        require(maxCompressionRatio > 0.0) { "maxCompressionRatio must be positive" }
        require(maxSingleEntryBytes > 0L) { "maxSingleEntryBytes must be positive" }
    }

    fun validate(originalFilename: String, file: Path): EpubValidationResult {
        val safeName = originalFilename.trim()
        if (!safeName.lowercase().endsWith(".epub")) {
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
            val read = input.readNBytes(header, 0, 4)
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
        var maxSingleObserved = 0L
        var mimetypeContent: String? = null
        var hasContainerXml = false
        var containerXmlBytes = 0L
        val seenEntries = HashSet<String>()
        val buffer = ByteArray(8192)

        try {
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
                    val normalizedName = normalizeZipEntryPath(name)
                    if (!seenEntries.add(normalizedName)) {
                        throw BookValidationException("Duplicate ZIP entry path detected: $name")
                    }

                    if (normalizedName == CONTAINER_XML_PATH && !entry.isDirectory) {
                        hasContainerXml = true
                    }

                    var entryBytes = 0L
                    val isMimetype = normalizedName == MIMETYPE_PATH && !entry.isDirectory
                    val isContainer = normalizedName == CONTAINER_XML_PATH && !entry.isDirectory
                    val mimetypeBuf = if (isMimetype) ByteArray(MAX_MIMETYPE_BYTES) else null
                    var mimetypeLen = 0

                    while (true) {
                        val read = zis.read(buffer)
                        if (read == -1) break
                        entryBytes += read
                        totalUncompressed += read

                        if (entryBytes > maxSingleEntryBytes) {
                            throw BookValidationException(
                                "EPUB entry '$name' exceeds single-entry limit ($maxSingleEntryBytes bytes)",
                            )
                        }
                        if (totalUncompressed > maxUncompressedBytes) {
                            throw BookValidationException(
                                "EPUB uncompressed size exceeds safety limit ($maxUncompressedBytes bytes)",
                            )
                        }

                        if (isMimetype && mimetypeBuf != null) {
                            if (entryBytes > MAX_MIMETYPE_BYTES) {
                                throw BookValidationException("EPUB mimetype entry is abnormally large")
                            }
                            System.arraycopy(buffer, 0, mimetypeBuf, mimetypeLen, read)
                            mimetypeLen += read
                        }
                        if (isContainer) {
                            containerXmlBytes += read
                            if (containerXmlBytes > MAX_CONTAINER_XML_BYTES) {
                                throw BookValidationException("EPUB META-INF/container.xml exceeds size limit")
                            }
                        }

                        // Check compression ratio progressively while streaming large entries
                        if (totalUncompressed > RATIO_CHECK_THRESHOLD_BYTES) {
                            val overallRatio = totalUncompressed.toDouble() / fileSize.toDouble()
                            if (overallRatio > maxCompressionRatio) {
                                throw BookValidationException(
                                    "EPUB compression ratio (${"%.1f".format(overallRatio)}x) exceeds Zip Bomb limit (${maxCompressionRatio}x)",
                                )
                            }
                        }
                    }

                    if (entryBytes > maxSingleObserved) {
                        maxSingleObserved = entryBytes
                    }

                    if (isMimetype && mimetypeBuf != null) {
                        mimetypeContent = String(mimetypeBuf, 0, mimetypeLen, Charsets.US_ASCII).trim()
                    }

                    zis.closeEntry()
                }
            }
        } catch (e: BookValidationException) {
            throw e
        } catch (e: ZipException) {
            throw BookValidationException("Invalid or corrupted EPUB ZIP archive", e)
        } catch (e: IllegalArgumentException) {
            throw BookValidationException("Malformed EPUB ZIP archive entry", e)
        }

        val verifiedMimetype = mimetypeContent
        if (verifiedMimetype != EXPECTED_MIMETYPE) {
            throw BookValidationException("Missing or invalid EPUB mimetype entry")
        }
        if (!hasContainerXml || containerXmlBytes <= 0L) {
            throw BookValidationException("Missing or empty required META-INF/container.xml entry")
        }

        return EpubValidationResult(
            fileSizeBytes = fileSize,
            entryCount = entryCount,
            totalUncompressedBytes = totalUncompressed,
            mimetype = verifiedMimetype,
            maxSingleEntryBytesObserved = maxSingleObserved,
        )
    }

    companion object {
        const val EXPECTED_MIMETYPE: String = "application/epub+zip"
        const val MIMETYPE_PATH: String = "mimetype"
        const val CONTAINER_XML_PATH: String = "META-INF/container.xml"
        private const val MAX_MIMETYPE_BYTES: Int = 128
        private const val MAX_CONTAINER_XML_BYTES: Long = 1024L * 1024L
        private const val RATIO_CHECK_THRESHOLD_BYTES: Long = 256L * 1024L

        private val driveLetterRegex = Regex("""^[A-Za-z]:""")

        /**
         * Strict Zip Slip / unsafe path check:
         * rejects blank names, null/control chars, backslashes, leading slashes, drive letters / colons,
         * and any `..` path segment.
         */
        fun isUnsafeZipPath(entryName: String): Boolean {
            if (entryName.isBlank()) return true
            if (entryName.any { it.code < 0x20 || it.code == 0x7F }) return true
            if (entryName.contains('\\')) return true
            if (entryName.startsWith('/')) return true
            if (driveLetterRegex.containsMatchIn(entryName) || entryName.contains(':')) return true
            val segments = entryName.split('/')
            return segments.any { it == ".." }
        }

        internal fun normalizeZipEntryPath(entryName: String): String {
            val cleaned = mutableListOf<String>()
            for (segment in entryName.split('/')) {
                if (segment.isEmpty() || segment == ".") continue
                if (segment == "..") {
                    throw BookValidationException("Blocked unsafe ZIP path traversal segment in: $entryName")
                }
                cleaned.add(segment)
            }
            val joined = cleaned.joinToString("/")
            return if (entryName.endsWith('/') && joined.isNotEmpty()) "$joined/" else joined
        }
    }
}
