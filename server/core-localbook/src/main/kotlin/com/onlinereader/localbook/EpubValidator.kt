package com.onlinereader.localbook

import java.io.EOFException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipException
import java.util.zip.ZipFile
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
 *   and duplicate normalized entry names) in both local file headers and the central directory
 * - Guards against Zip Bomb (actual streamed byte counting, entry cap, single-entry byte cap,
 *   total uncompressed cap, and compression-ratio guard) in both `ZipInputStream` and `ZipFile`
 * - Rejects local-header vs central-directory polyglot ZIPs if normalized entry sets, raw entry names,
 *   or streamed entry sizes diverge
 * - Verifies required EPUB structure (`mimetype` == `application/epub+zip` and non-empty `META-INF/container.xml`)
 *   in both views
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

        var localEntryCount = 0
        var localTotalUncompressed = 0L
        var localMaxSingleObserved = 0L
        var localMimetypeContent: String? = null
        var localHasContainerXml = false
        var localContainerXmlBytes = 0L
        val localRawNamesByNormalized = HashMap<String, String>()
        val localSizesByNormalized = HashMap<String, Long>()
        val buffer = ByteArray(8192)

        // Pass 1: Stream local file headers via ZipInputStream
        try {
            ZipInputStream(Files.newInputStream(file), StandardCharsets.UTF_8).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    localEntryCount++
                    if (localEntryCount > maxEntries) {
                        throw BookValidationException("EPUB archive exceeds maximum entry count ($maxEntries)")
                    }

                    val name = entry.name
                    if (isUnsafeZipPath(name)) {
                        throw BookValidationException("Blocked unsafe ZIP entry path: $name")
                    }
                    val normalizedName = normalizeZipEntryPath(name)
                    if (localRawNamesByNormalized.putIfAbsent(normalizedName, name) != null) {
                        throw BookValidationException("Duplicate ZIP entry path detected: $name")
                    }

                    if (normalizedName == CONTAINER_XML_PATH && !entry.isDirectory) {
                        localHasContainerXml = true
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
                        localTotalUncompressed += read

                        if (entryBytes > maxSingleEntryBytes) {
                            throw BookValidationException(
                                "EPUB entry '$name' exceeds single-entry limit ($maxSingleEntryBytes bytes)",
                            )
                        }
                        if (localTotalUncompressed > maxUncompressedBytes) {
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
                            localContainerXmlBytes += read
                            if (localContainerXmlBytes > MAX_CONTAINER_XML_BYTES) {
                                throw BookValidationException("EPUB META-INF/container.xml exceeds size limit")
                            }
                        }

                        // Check compression ratio progressively while streaming large entries
                        if (localTotalUncompressed > RATIO_CHECK_THRESHOLD_BYTES) {
                            val overallRatio = localTotalUncompressed.toDouble() / fileSize.toDouble()
                            if (overallRatio > maxCompressionRatio) {
                                throw BookValidationException(
                                    "EPUB compression ratio (${"%.1f".format(overallRatio)}x) exceeds Zip Bomb limit (${maxCompressionRatio}x)",
                                )
                            }
                        }
                    }

                    localSizesByNormalized[normalizedName] = entryBytes
                    if (entryBytes > localMaxSingleObserved) {
                        localMaxSingleObserved = entryBytes
                    }

                    if (isMimetype && mimetypeBuf != null) {
                        localMimetypeContent = String(mimetypeBuf, 0, mimetypeLen, Charsets.US_ASCII).trim()
                    }

                    zis.closeEntry()
                }
            }
        } catch (e: BookValidationException) {
            throw e
        } catch (e: ZipException) {
            throw BookValidationException("Invalid or corrupted EPUB ZIP archive", e)
        } catch (e: EOFException) {
            throw BookValidationException("Truncated or corrupted EPUB ZIP archive", e)
        } catch (e: IllegalArgumentException) {
            throw BookValidationException("Malformed EPUB ZIP archive entry", e)
        }

        if (localMimetypeContent != EXPECTED_MIMETYPE) {
            throw BookValidationException("Missing or invalid EPUB mimetype entry")
        }
        if (!localHasContainerXml || localContainerXmlBytes <= 0L) {
            throw BookValidationException("Missing or empty required META-INF/container.xml entry")
        }

        // Pass 2: Enumerate and stream-verify central-directory entries via ZipFile
        // (closes ZipInputStream vs ZipFile polyglot ZIP gap)
        var cdEntryCount = 0
        var cdTotalUncompressed = 0L
        var cdMaxSingleObserved = 0L
        var cdMimetypeContent: String? = null
        var cdHasContainerXml = false
        var cdContainerXmlBytes = 0L
        val cdRawNamesByNormalized = HashMap<String, String>()
        val cdSizesByNormalized = HashMap<String, Long>()

        try {
            ZipFile(file.toFile(), StandardCharsets.UTF_8).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    cdEntryCount++
                    if (cdEntryCount > maxEntries) {
                        throw BookValidationException("EPUB central directory exceeds maximum entry count ($maxEntries)")
                    }

                    val name = entry.name
                    if (isUnsafeZipPath(name)) {
                        throw BookValidationException("Blocked unsafe ZIP central-directory entry path: $name")
                    }
                    val normalizedName = normalizeZipEntryPath(name)
                    if (cdRawNamesByNormalized.putIfAbsent(normalizedName, name) != null) {
                        throw BookValidationException("Duplicate ZIP central-directory entry path detected: $name")
                    }

                    if (normalizedName == CONTAINER_XML_PATH && !entry.isDirectory) {
                        cdHasContainerXml = true
                    }

                    var entryBytes = 0L
                    val isMimetype = normalizedName == MIMETYPE_PATH && !entry.isDirectory
                    val isContainer = normalizedName == CONTAINER_XML_PATH && !entry.isDirectory
                    val mimetypeBuf = if (isMimetype) ByteArray(MAX_MIMETYPE_BYTES) else null
                    var mimetypeLen = 0

                    // Never trust header entry.size; always stream and count actual decompressed bytes
                    zip.getInputStream(entry).use { entryStream ->
                        while (true) {
                            val read = entryStream.read(buffer)
                            if (read == -1) break
                            entryBytes += read
                            cdTotalUncompressed += read

                            if (entryBytes > maxSingleEntryBytes) {
                                throw BookValidationException(
                                    "EPUB central-directory entry '$name' exceeds single-entry limit ($maxSingleEntryBytes bytes)",
                                )
                            }
                            if (cdTotalUncompressed > maxUncompressedBytes) {
                                throw BookValidationException(
                                    "EPUB central-directory uncompressed size exceeds safety limit ($maxUncompressedBytes bytes)",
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
                                cdContainerXmlBytes += read
                                if (cdContainerXmlBytes > MAX_CONTAINER_XML_BYTES) {
                                    throw BookValidationException("EPUB META-INF/container.xml exceeds size limit")
                                }
                            }

                            if (cdTotalUncompressed > RATIO_CHECK_THRESHOLD_BYTES) {
                                val overallRatio = cdTotalUncompressed.toDouble() / fileSize.toDouble()
                                if (overallRatio > maxCompressionRatio) {
                                    throw BookValidationException(
                                        "EPUB central-directory compression ratio (${"%.1f".format(overallRatio)}x) exceeds Zip Bomb limit (${maxCompressionRatio}x)",
                                    )
                                }
                            }
                        }
                    }

                    cdSizesByNormalized[normalizedName] = entryBytes
                    if (entryBytes > cdMaxSingleObserved) {
                        cdMaxSingleObserved = entryBytes
                    }

                    if (isMimetype && mimetypeBuf != null) {
                        cdMimetypeContent = String(mimetypeBuf, 0, mimetypeLen, Charsets.US_ASCII).trim()
                    }
                }
            }
        } catch (e: BookValidationException) {
            throw e
        } catch (e: ZipException) {
            throw BookValidationException("Invalid or corrupted EPUB central directory", e)
        } catch (e: EOFException) {
            throw BookValidationException("Truncated or corrupted EPUB central directory", e)
        } catch (e: IllegalArgumentException) {
            throw BookValidationException("Malformed EPUB central-directory entry", e)
        }

        if (localRawNamesByNormalized.keys != cdRawNamesByNormalized.keys) {
            throw BookValidationException("EPUB local headers and central directory entry sets diverge")
        }
        for ((normalizedName, localRawName) in localRawNamesByNormalized) {
            if (cdRawNamesByNormalized[normalizedName] != localRawName) {
                throw BookValidationException("EPUB local header and central directory entry name mismatch for '$normalizedName'")
            }
            if (cdSizesByNormalized[normalizedName] != localSizesByNormalized[normalizedName]) {
                throw BookValidationException("EPUB local header and central directory entry size mismatch for '$normalizedName'")
            }
        }

        val verifiedMimetype = cdMimetypeContent
        if (verifiedMimetype != EXPECTED_MIMETYPE) {
            throw BookValidationException("Missing or invalid EPUB central-directory mimetype entry")
        }
        if (!cdHasContainerXml || cdContainerXmlBytes <= 0L) {
            throw BookValidationException("Missing or empty required META-INF/container.xml entry in central directory")
        }

        return EpubValidationResult(
            fileSizeBytes = fileSize,
            entryCount = cdEntryCount,
            totalUncompressedBytes = maxOf(localTotalUncompressed, cdTotalUncompressed),
            mimetype = verifiedMimetype,
            maxSingleEntryBytesObserved = maxOf(localMaxSingleObserved, cdMaxSingleObserved),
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
