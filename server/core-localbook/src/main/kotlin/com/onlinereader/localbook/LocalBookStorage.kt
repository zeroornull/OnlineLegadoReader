package com.onlinereader.localbook

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID

data class StoredBookFile(
    val storedFilename: String,
    val absolutePath: Path,
    val sizeBytes: Long,
    val sha256: String,
    val extension: String,
    val bookId: String = storedFilename.substringBefore('.'),
)

data class TempUploadFile(
    val path: Path,
    val sizeBytes: Long,
    val sha256: String,
)

data class BookDeleteResult(
    val bookId: String,
    val deletedFiles: List<String>,
) {
    val deletedCount: Int get() = deletedFiles.size
}

data class ByteRange(
    val start: Long,
    val endInclusive: Long,
    val totalSize: Long,
) {
    init {
        require(totalSize > 0L) { "totalSize must be positive" }
        require(start in 0L until totalSize) { "start ($start) out of bounds for totalSize=$totalSize" }
        require(endInclusive in start until totalSize) { "endInclusive ($endInclusive) out of bounds" }
    }

    val contentLength: Long get() = endInclusive - start + 1L

    val contentRangeHeader: String get() = "bytes $start-$endInclusive/$totalSize"
}

sealed interface RangeParseResult {
    data object NoRange : RangeParseResult
    data class Satisfiable(val range: ByteRange) : RangeParseResult
    data class Unsatisfiable(val totalSize: Long, val reason: String) : RangeParseResult
}

/**
 * Safe RFC 9110 single-range HTTP `Range` header parser for serving local EPUB/TXT files.
 */
object HttpRangeParser {
    private val singleRangeRegex = Regex("""^bytes=(\d*)-(\d*)$""", RegexOption.IGNORE_CASE)

    fun parseSingleRange(rangeHeader: String?, totalSize: Long): RangeParseResult {
        if (rangeHeader.isNullOrBlank()) return RangeParseResult.NoRange
        if (totalSize <= 0L) {
            return RangeParseResult.Unsatisfiable(totalSize, "Resource is empty")
        }

        val trimmed = rangeHeader.trim()
        val match = singleRangeRegex.matchEntire(trimmed)
            ?: return RangeParseResult.Unsatisfiable(totalSize, "Unsupported or malformed Range header")

        val startStr = match.groupValues[1]
        val endStr = match.groupValues[2]
        if (startStr.isEmpty() && endStr.isEmpty()) {
            return RangeParseResult.Unsatisfiable(totalSize, "Empty byte range")
        }

        return when {
            // Suffix-byte-range-spec: bytes=-500 (last 500 bytes)
            startStr.isEmpty() -> {
                val suffixLength = endStr.toLongOrNull()
                    ?: return RangeParseResult.Unsatisfiable(totalSize, "Invalid suffix length")
                if (suffixLength <= 0L) {
                    return RangeParseResult.Unsatisfiable(totalSize, "Suffix length must be positive")
                }
                val start = (totalSize - suffixLength).coerceAtLeast(0L)
                RangeParseResult.Satisfiable(ByteRange(start, totalSize - 1L, totalSize))
            }

            // Open-ended range: bytes=1024-
            endStr.isEmpty() -> {
                val start = startStr.toLongOrNull()
                    ?: return RangeParseResult.Unsatisfiable(totalSize, "Invalid range start")
                if (start < 0L || start >= totalSize) {
                    return RangeParseResult.Unsatisfiable(totalSize, "Range start beyond end of file")
                }
                RangeParseResult.Satisfiable(ByteRange(start, totalSize - 1L, totalSize))
            }

            // Explicit range: bytes=0-1023
            else -> {
                val start = startStr.toLongOrNull()
                    ?: return RangeParseResult.Unsatisfiable(totalSize, "Invalid range start")
                val rawEnd = endStr.toLongOrNull()
                    ?: return RangeParseResult.Unsatisfiable(totalSize, "Invalid range end")
                if (start < 0L || start >= totalSize || rawEnd < start) {
                    return RangeParseResult.Unsatisfiable(totalSize, "Range start/end out of bounds")
                }
                val clampedEnd = rawEnd.coerceAtMost(totalSize - 1L)
                RangeParseResult.Satisfiable(ByteRange(start, clampedEnd, totalSize))
            }
        }
    }
}

/**
 * Stores validated local books and sidecars (TXT chapter index, extracted EPUB cover) under
 * strict UUID-based filenames inside a confined root directory.
 */
class LocalBookStorage(
    private val rootDir: Path,
) {
    private val allowedBookExtensions = setOf("txt", "epub")
    private val allowedCoverExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "avif")
    private val uuidRegex = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$")
    private val safeTokenRegex = Regex(
        """^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\.(?:txt|epub|idx\.json|cover\.(?:jpg|jpeg|png|webp|gif|avif))$""",
    )
    private val realRoot: Path
    private val stagingDir: Path
    private val safeTempPrefixRegex = Regex("""^[A-Za-z0-9._-]{3,64}$""")
    private val supportsPosix: Boolean = try {
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    } catch (_: Exception) {
        false
    }

    init {
        Files.createDirectories(rootDir)
        realRoot = rootDir.toRealPath()
        stagingDir = realRoot.resolve(".tmp")
        ensureStagingDir()
    }

    fun rootPath(): Path = realRoot

    fun allocateBookId(): String = UUID.randomUUID().toString()

    fun isValidBookId(bookId: String): Boolean = uuidRegex.matches(bookId)

    fun txtFilename(bookId: String): String {
        requireValidBookId(bookId)
        return "$bookId.txt"
    }

    fun epubFilename(bookId: String): String {
        requireValidBookId(bookId)
        return "$bookId.epub"
    }

    fun indexFilename(bookId: String): String {
        requireValidBookId(bookId)
        return "$bookId.idx.json"
    }

    fun coverFilename(bookId: String, extension: String): String {
        requireValidBookId(bookId)
        val ext = extension.lowercase().trimStart('.')
        if (ext !in allowedCoverExtensions) {
            throw BookValidationException("Unsupported cover image extension: .$ext")
        }
        return "$bookId.cover.$ext"
    }

    /**
     * Enforces per-user storage quota without integer overflow.
     * Throws [QuotaExceededException] (subclass of [BookValidationException]) when quota would be exceeded.
     */
    fun checkUserQuota(usedBytes: Long, incomingBytes: Long, maxQuotaBytes: Long) {
        if (usedBytes < 0L) {
            throw BookValidationException("Used storage bytes cannot be negative")
        }
        if (incomingBytes < 0L) {
            throw BookValidationException("Incoming file size cannot be negative")
        }
        if (maxQuotaBytes <= 0L) {
            throw QuotaExceededException(usedBytes, incomingBytes, maxQuotaBytes)
        }
        val remaining = maxQuotaBytes - usedBytes
        if (remaining < 0L || incomingBytes > remaining) {
            throw QuotaExceededException(usedBytes, incomingBytes, maxQuotaBytes)
        }
    }

    /**
     * Streams an incoming upload into a private staging temp file while computing SHA-256 and
     * enforcing [maxBytes]. Immediately aborts and deletes the temp file if [maxBytes] is exceeded
     * or an I/O failure occurs.
     */
    fun streamToTempFile(
        inputStream: InputStream,
        maxBytes: Long,
        prefix: String = "upload-",
    ): TempUploadFile {
        if (maxBytes <= 0L) {
            throw BookValidationException("Upload byte limit must be positive")
        }
        val tempFile = createStagingTempFile(prefix)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        var totalBytes = 0L

        try {
            Files.newOutputStream(tempFile, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { out ->
                while (true) {
                    val read = inputStream.read(buffer)
                    if (read == -1) break
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        throw BookValidationException(
                            "Upload exceeds maximum allowed size ($maxBytes bytes)",
                        )
                    }
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
            val sha256 = digest.digest().toHexLower()
            return TempUploadFile(path = tempFile, sizeBytes = totalBytes, sha256 = sha256)
        } catch (t: Throwable) {
            Files.deleteIfExists(tempFile)
            throw t
        }
    }

    /**
     * Streams an upload, runs optional [validator] on the temp file, and atomically stores it under a UUID filename.
     * Always cleans up the temp file on validation or I/O failure.
     */
    fun storeFromStream(
        inputStream: InputStream,
        extension: String,
        maxBytes: Long,
        bookId: String = allocateBookId(),
        validator: ((Path) -> Unit)? = null,
    ): StoredBookFile {
        val ext = normalizeBookExtension(extension)
        requireValidBookId(bookId)
        val staged = streamToTempFile(inputStream, maxBytes, prefix = "book-$ext-")
        try {
            if (staged.sizeBytes <= 0L) {
                throw BookValidationException("Uploaded .$ext file is empty")
            }
            validator?.invoke(staged.path)
            val storedName = "$bookId.$ext"
            val dest = resolveSafe(storedName)
            moveIntoPlace(staged.path, dest)
            return StoredBookFile(
                storedFilename = storedName,
                absolutePath = dest,
                sizeBytes = staged.sizeBytes,
                sha256 = staged.sha256,
                extension = ext,
                bookId = bookId,
            )
        } catch (t: Throwable) {
            Files.deleteIfExists(staged.path)
            throw t
        }
    }

    /**
     * Backwards-compatible helper: stores an already-validated temp file under a UUID filename.
     */
    fun storeValidatedTempFile(tempFile: Path, extension: String): StoredBookFile {
        return storeValidatedTempFile(tempFile, extension, allocateBookId())
    }

    fun storeValidatedTempFile(tempFile: Path, extension: String, bookId: String): StoredBookFile {
        val ext = normalizeBookExtension(extension)
        requireValidBookId(bookId)
        if (!Files.isRegularFile(tempFile)) {
            throw BookValidationException("Temp file does not exist")
        }

        val sha256 = computeSha256(tempFile)
        val size = Files.size(tempFile)
        val storedName = "$bookId.$ext"
        val dest = resolveSafe(storedName)

        moveIntoPlace(tempFile, dest)
        return StoredBookFile(
            storedFilename = storedName,
            absolutePath = dest,
            sizeBytes = size,
            sha256 = sha256,
            extension = ext,
            bookId = bookId,
        )
    }

    /**
     * Stores an extracted EPUB cover image safely as `<bookId>.cover.<ext>`.
     */
    fun storeCoverBytes(
        bookId: String,
        extension: String,
        bytes: ByteArray,
        maxCoverBytes: Long = 5L * 1024 * 1024,
    ): Path {
        if (bytes.isEmpty()) {
            throw BookValidationException("Cover image bytes are empty")
        }
        if (bytes.size.toLong() > maxCoverBytes) {
            throw BookValidationException("Cover image size (${bytes.size} bytes) exceeds limit ($maxCoverBytes bytes)")
        }
        val filename = coverFilename(bookId, extension)
        return storeSidecarBytes(filename, bytes)
    }

    /**
     * Atomically writes a validated sidecar file (e.g. `.idx.json` or `.cover.<ext>`) via temp + move.
     */
    fun storeSidecarBytes(storedSidecarFilename: String, bytes: ByteArray): Path {
        val dest = resolveSafe(storedSidecarFilename)
        val tmp = createStagingTempFile("sidecar-")
        try {
            Files.write(tmp, bytes)
            moveIntoPlace(tmp, dest)
            return dest
        } catch (t: Throwable) {
            Files.deleteIfExists(tmp)
            throw t
        }
    }

    /**
     * Moves a staged temp file into a validated UUID filename inside [rootDir].
     */
    internal fun moveStagedFile(tempFile: Path, targetStoredFilename: String): Path {
        val dest = resolveSafe(targetStoredFilename)
        moveIntoPlace(tempFile, dest)
        return dest
    }

    /**
     * Creates a private staging temp file inside `<rootDir>/.tmp` (never OS `/tmp`) with
     * owner-only POSIX permissions (`rw-------`) when supported by the filesystem.
     */
    fun createStagingTempFile(prefix: String = "upload-"): Path {
        if (!safeTempPrefixRegex.matches(prefix) || prefix.contains("..")) {
            throw BookValidationException("Invalid staging temp file prefix")
        }
        ensureStagingDir()
        return if (supportsPosix) {
            val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            Files.createTempFile(stagingDir, prefix, ".tmp", attrs)
        } else {
            Files.createTempFile(stagingDir, prefix, ".tmp")
        }
    }

    private fun ensureStagingDir() {
        if (supportsPosix) {
            val dirPerms = PosixFilePermissions.fromString("rwx------")
            if (!Files.exists(stagingDir, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(stagingDir, PosixFilePermissions.asFileAttribute(dirPerms))
            } else {
                if (Files.isSymbolicLink(stagingDir) || !Files.isDirectory(stagingDir, LinkOption.NOFOLLOW_LINKS)) {
                    throw BookValidationException("Staging directory is invalid or a symbolic link")
                }
                try {
                    Files.setPosixFilePermissions(stagingDir, dirPerms)
                } catch (_: Exception) {
                    // Best effort when directory permissions cannot be tightened
                }
            }
        } else {
            Files.createDirectories(stagingDir)
            if (Files.isSymbolicLink(stagingDir) || !Files.isDirectory(stagingDir, LinkOption.NOFOLLOW_LINKS)) {
                throw BookValidationException("Staging directory is invalid or a symbolic link")
            }
        }
    }

    /**
     * Strictly resolves a stored UUID filename inside [realRoot], blocking path traversal,
     * symlinks escaping the root, and any non-UUID filename tokens.
     */
    fun resolveSafe(storedFilename: String): Path {
        if (!safeTokenRegex.matches(storedFilename)) {
            throw BookValidationException("Invalid stored filename token")
        }
        val candidate = realRoot.resolve(storedFilename).normalize()
        if (!candidate.startsWith(realRoot) || candidate.parent != realRoot) {
            throw BookValidationException("Path traversal detected")
        }
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(candidate)) {
                throw BookValidationException("Symlink access is not allowed in local book storage")
            }
            val realCandidate = candidate.toRealPath()
            if (!realCandidate.startsWith(realRoot) || realCandidate.parent != realRoot) {
                throw BookValidationException("Path traversal detected via real path check")
            }
        }
        return candidate
    }

    /**
     * Safely deletes a book's main file plus all associated sidecars (`.idx.json`, `.cover.*`,
     * and any caller-specified extra sidecars belonging to the same [bookId]).
     */
    fun deleteBookFiles(
        storedFilename: String,
        extraSidecars: Collection<String> = emptyList(),
    ): BookDeleteResult {
        val mainPath = resolveSafe(storedFilename)
        val bookId = storedFilename.substringBefore('.')
        requireValidBookId(bookId)

        val candidates = linkedSetOf(
            storedFilename,
            "$bookId.txt",
            "$bookId.epub",
            "$bookId.idx.json",
        )
        for (ext in allowedCoverExtensions) {
            candidates.add("$bookId.cover.$ext")
        }
        for (extra in extraSidecars) {
            if (!extra.startsWith("$bookId.")) {
                throw BookValidationException("Extra sidecar '$extra' does not belong to book '$bookId'")
            }
            candidates.add(extra)
        }

        // Validate every candidate path before deleting any file
        val resolvedTargets = candidates.associateWith { resolveSafe(it) }
        val deleted = mutableListOf<String>()
        // Delete main file first, then sidecars
        if (Files.deleteIfExists(mainPath)) {
            deleted.add(storedFilename)
        }
        for ((token, path) in resolvedTargets) {
            if (token == storedFilename) continue
            if (Files.deleteIfExists(path)) {
                deleted.add(token)
            }
        }
        return BookDeleteResult(bookId = bookId, deletedFiles = deleted)
    }

    fun deleteBookById(bookId: String, extraSidecars: Collection<String> = emptyList()): BookDeleteResult {
        requireValidBookId(bookId)
        val candidates = linkedSetOf(
            "$bookId.txt",
            "$bookId.epub",
            "$bookId.idx.json",
        )
        for (ext in allowedCoverExtensions) {
            candidates.add("$bookId.cover.$ext")
        }
        for (extra in extraSidecars) {
            if (!extra.startsWith("$bookId.")) {
                throw BookValidationException("Extra sidecar '$extra' does not belong to book '$bookId'")
            }
            candidates.add(extra)
        }
        val resolvedTargets = candidates.associateWith { resolveSafe(it) }
        val deleted = mutableListOf<String>()
        for ((token, path) in resolvedTargets) {
            if (Files.deleteIfExists(path)) {
                deleted.add(token)
            }
        }
        return BookDeleteResult(bookId = bookId, deletedFiles = deleted)
    }

    /**
     * Opens a read-only [FileChannel] for range serving. Caller is responsible for closing it.
     */
    fun openReadChannel(storedFilename: String): FileChannel {
        val path = resolveSafe(storedFilename)
        if (!Files.isRegularFile(path)) {
            throw BookValidationException("Stored file does not exist")
        }
        return FileChannel.open(path, StandardOpenOption.READ)
    }

    /**
     * Reads a bounded byte range from a stored file using [FileChannel] (O(1) seek).
     */
    fun readByteRange(
        storedFilename: String,
        range: ByteRange,
        maxSliceBytes: Long = 16L * 1024 * 1024,
    ): ByteArray {
        val length = range.contentLength
        if (length > maxSliceBytes) {
            throw BookValidationException("Requested range ($length bytes) exceeds max slice limit ($maxSliceBytes bytes)")
        }
        openReadChannel(storedFilename).use { channel ->
            val fileSize = channel.size()
            if (range.endInclusive >= fileSize) {
                throw BookValidationException("Requested range exceeds current file size ($fileSize bytes)")
            }
            val result = ByteArray(length.toInt())
            val buffer = ByteBuffer.wrap(result)
            var pos = range.start
            while (buffer.hasRemaining()) {
                val read = channel.read(buffer, pos)
                if (read == -1) break
                pos += read
            }
            if (buffer.hasRemaining()) {
                throw BookValidationException("Unexpected EOF while reading byte range")
            }
            return result
        }
    }

    fun computeSha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        Files.newInputStream(path).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHexLower()
    }

    private fun requireValidBookId(bookId: String) {
        if (!uuidRegex.matches(bookId)) {
            throw BookValidationException("Invalid book UUID token")
        }
    }

    private fun normalizeBookExtension(extension: String): String {
        val ext = extension.lowercase().trimStart('.')
        if (ext !in allowedBookExtensions) {
            throw BookValidationException("Unsupported local book extension: .$ext")
        }
        return ext
    }

    private fun moveIntoPlace(source: Path, dest: Path) {
        try {
            Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: FileSystemException) {
            Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

internal fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }
