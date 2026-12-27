package com.onlinereader.localbook

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ArchiveChapter(
    val index: Int,
    val title: String,
    val content: String,
)

data class ArchiveBookSpec(
    val title: String,
    val author: String? = null,
    val language: String = "zh-CN",
    val description: String? = null,
    val identifier: String? = null,
    val coverBytes: ByteArray? = null,
    val coverMediaType: String? = null,
    val chapters: List<ArchiveChapter>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArchiveBookSpec) return false
        return title == other.title &&
            author == other.author &&
            language == other.language &&
            description == other.description &&
            identifier == other.identifier &&
            coverBytes.contentEqualsNullable(other.coverBytes) &&
            coverMediaType == other.coverMediaType &&
            chapters == other.chapters
    }

    override fun hashCode(): Int {
        var result = title.hashCode()
        result = 31 * result + (author?.hashCode() ?: 0)
        result = 31 * result + language.hashCode()
        result = 31 * result + (description?.hashCode() ?: 0)
        result = 31 * result + (identifier?.hashCode() ?: 0)
        result = 31 * result + (coverBytes?.contentHashCode() ?: 0)
        result = 31 * result + (coverMediaType?.hashCode() ?: 0)
        result = 31 * result + chapters.hashCode()
        return result
    }

    override fun toString(): String =
        "ArchiveBookSpec(title=$title, author=$author, language=$language, identifier=$identifier, " +
            "coverSize=${coverBytes?.size ?: 0}, coverMediaType=$coverMediaType, chapterCount=${chapters.size})"
}

data class ArchiveWriteResult(
    val outputPath: Path,
    val sizeBytes: Long,
    val chapterCount: Int,
    val includedCover: Boolean,
    val sha256: String,
)

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this === other -> true
    this == null || other == null -> false
    else -> this.contentEquals(other)
}

/**
 * Generates valid, self-contained EPUB 3.0 archives from plain-text chapter specs.
 *
 * Security and compatibility guarantees:
 * - Entry 1 is always `mimetype` (`application/epub+zip`), `ZipEntry.STORED`, with precomputed
 *   size, compressedSize, CRC-32, and zero extra bytes.
 * - All chapter text and metadata are strictly XML-escaped and stripped of illegal XML 1.0
 *   control characters and unpaired UTF-16 surrogates; raw untrusted HTML is never emitted.
 * - XML documents omit `<!DOCTYPE>` declarations so they satisfy strict XXE-hardened parsers
 *   (including [EpubMetadataExtractor]) as well as EPUB 3 readers such as `foliate-js`.
 * - Optional cover images must pass raster magic-byte verification (`png`, `jpeg`, `gif`, `webp`)
 *   and `maxCoverBytes`; invalid, spoofed, SVG, or oversized covers are silently skipped.
 * - Writes atomically via a sibling temp file while enforcing `maxChapters`,
 *   `maxTotalUncompressedBytes`, and `maxFileBytes` and computing a streaming SHA-256 digest.
 */
class EpubArchiveWriter(
    private val maxChapters: Int = DEFAULT_MAX_CHAPTERS,
    private val maxTotalUncompressedBytes: Long = DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxCoverBytes: Long = DEFAULT_MAX_COVER_BYTES,
) {
    init {
        require(maxChapters > 0) { "maxChapters must be positive" }
        require(maxTotalUncompressedBytes > 0L) { "maxTotalUncompressedBytes must be positive" }
        require(maxFileBytes > 0L) { "maxFileBytes must be positive" }
        require(maxCoverBytes > 0L) { "maxCoverBytes must be positive" }
    }

    fun writeToFile(spec: ArchiveBookSpec, targetPath: Path): ArchiveWriteResult {
        if (spec.chapters.isEmpty()) {
            throw BookValidationException("Cannot write EPUB archive with no chapters")
        }
        if (spec.chapters.size > maxChapters) {
            throw BookValidationException(
                "EPUB chapter count (${spec.chapters.size}) exceeds limit ($maxChapters)",
            )
        }

        val resolvedTarget = prepareArchiveTargetPath(targetPath)
        val bookTitle = sanitizeSingleLineXmlText(spec.title).ifBlank { DEFAULT_TITLE }
        val bookAuthor = spec.author?.let(::sanitizeSingleLineXmlText)?.ifBlank { null }
        val bookLanguage = sanitizeSingleLineXmlText(spec.language).ifBlank { DEFAULT_LANGUAGE }
        val bookDescription = spec.description?.let(::sanitizeMultilineXmlText)?.ifBlank { null }
        val bookIdentifier = spec.identifier?.let(::sanitizeSingleLineXmlText)?.ifBlank { null }
            ?: "urn:uuid:${UUID.randomUUID()}"
        val modifiedTimestamp = MODIFIED_FORMATTER.format(Instant.now())
        val tocHeading = if (bookLanguage.lowercase(Locale.ROOT).startsWith("en")) {
            "Table of Contents"
        } else {
            "目录"
        }

        val validatedCover = validateCover(spec.coverBytes, spec.coverMediaType)
        val preparedChapters = spec.chapters.mapIndexed { idx, chapter ->
            val seq = idx + 1
            val id = String.format(Locale.ROOT, "ch_%04d", seq)
            val filename = "$id.xhtml"
            val title = sanitizeSingleLineXmlText(chapter.title).ifBlank { "第${seq}章" }
            PreparedChapter(
                seq = seq,
                id = id,
                filename = filename,
                title = title,
                rawContent = chapter.content,
            )
        }

        val tempFile = createSiblingTempFile(resolvedTarget, ".epub-archive-")
        var committed = false

        try {
            val countingOut = CountingDigestOutputStream(
                delegate = BufferedOutputStream(
                    Files.newOutputStream(
                        tempFile,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                    ),
                    16_384,
                ),
                maxBytes = maxFileBytes,
            )

            var totalUncompressed = 0L
            fun checkUncompressedBudget(byteCount: Long, label: String) {
                if (byteCount > maxTotalUncompressedBytes - totalUncompressed) {
                    throw BookValidationException(
                        "EPUB uncompressed size exceeds limit ($maxTotalUncompressedBytes bytes) at $label",
                    )
                }
                totalUncompressed += byteCount
            }

            ZipOutputStream(countingOut, StandardCharsets.UTF_8).use { zos ->
                zos.setLevel(Deflater.DEFAULT_COMPRESSION)

                // Entry 1 MUST be uncompressed `mimetype` with exact precomputed size/crc and zero extra bytes
                checkUncompressedBudget(MIMETYPE_BYTES.size.toLong(), EpubValidator.MIMETYPE_PATH)
                val mimetypeEntry = ZipEntry(EpubValidator.MIMETYPE_PATH).apply {
                    method = ZipEntry.STORED
                    size = MIMETYPE_BYTES.size.toLong()
                    compressedSize = MIMETYPE_BYTES.size.toLong()
                    crc = MIMETYPE_CRC32
                    time = FIXED_ZIP_TIME_MILLIS
                }
                zos.putNextEntry(mimetypeEntry)
                zos.write(MIMETYPE_BYTES)
                zos.closeEntry()

                fun writeDeflatedEntry(entryName: String, bytes: ByteArray) {
                    checkUncompressedBudget(bytes.size.toLong(), entryName)
                    val entry = ZipEntry(entryName).apply {
                        method = ZipEntry.DEFLATED
                        time = FIXED_ZIP_TIME_MILLIS
                    }
                    zos.putNextEntry(entry)
                    zos.write(bytes)
                    zos.closeEntry()
                }

                writeDeflatedEntry(EpubValidator.CONTAINER_XML_PATH, CONTAINER_XML_BYTES)
                writeDeflatedEntry(
                    OPF_PATH,
                    buildContentOpf(
                        identifier = bookIdentifier,
                        title = bookTitle,
                        author = bookAuthor,
                        language = bookLanguage,
                        description = bookDescription,
                        modifiedTimestamp = modifiedTimestamp,
                        cover = validatedCover,
                        chapters = preparedChapters,
                    ).toByteArray(StandardCharsets.UTF_8),
                )
                writeDeflatedEntry(
                    NAV_PATH,
                    buildNavXhtml(
                        language = bookLanguage,
                        tocHeading = tocHeading,
                        chapters = preparedChapters,
                    ).toByteArray(StandardCharsets.UTF_8),
                )
                writeDeflatedEntry(
                    NCX_PATH,
                    buildTocNcx(
                        identifier = bookIdentifier,
                        title = bookTitle,
                        author = bookAuthor,
                        chapters = preparedChapters,
                    ).toByteArray(StandardCharsets.UTF_8),
                )
                writeDeflatedEntry(STYLES_PATH, STYLES_CSS_BYTES)

                if (validatedCover != null) {
                    writeDeflatedEntry(validatedCover.entryPath, validatedCover.bytes)
                }

                for (chapter in preparedChapters) {
                    val xhtmlBytes = buildChapterXhtml(
                        language = bookLanguage,
                        title = chapter.title,
                        rawContent = chapter.rawContent,
                    ).toByteArray(StandardCharsets.UTF_8)
                    writeDeflatedEntry("$OEBPS_DIR/${chapter.filename}", xhtmlBytes)
                }
            }

            val sizeBytes = countingOut.bytesWritten
            val sha256 = countingOut.sha256Hex()
            moveArchiveIntoPlace(tempFile, resolvedTarget)
            committed = true

            return ArchiveWriteResult(
                outputPath = resolvedTarget,
                sizeBytes = sizeBytes,
                chapterCount = preparedChapters.size,
                includedCover = validatedCover != null,
                sha256 = sha256,
            )
        } finally {
            if (!committed) {
                Files.deleteIfExists(tempFile)
            }
        }
    }

    private fun validateCover(coverBytes: ByteArray?, coverMediaType: String?): ValidatedCover? {
        if (coverBytes == null || coverBytes.isEmpty()) return null
        if (coverBytes.size.toLong() > maxCoverBytes) return null

        val detectedExt = EpubMetadataExtractor.detectRasterImageExtension(coverBytes) ?: return null
        val canonicalMime = ALLOWED_COVER_EXT_TO_MIME[detectedExt] ?: return null

        val declaredRaw = coverMediaType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (!declaredRaw.isNullOrEmpty()) {
            val declaredExt = ALLOWED_COVER_MIME_TO_EXT[declaredRaw] ?: return null
            if (declaredExt != detectedExt) return null
        }

        val href = "images/cover.$detectedExt"
        return ValidatedCover(
            href = href,
            entryPath = "$OEBPS_DIR/$href",
            mediaType = canonicalMime,
            bytes = coverBytes,
        )
    }

    private fun buildContentOpf(
        identifier: String,
        title: String,
        author: String?,
        language: String,
        description: String?,
        modifiedTimestamp: String,
        cover: ValidatedCover?,
        chapters: List<PreparedChapter>,
    ): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append(
            """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book-id" xml:lang="${escapeXml(language)}">""",
        ).append('\n')
        append("""  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">""").append('\n')
        append("""    <dc:identifier id="book-id">""").append(escapeXml(identifier)).append("</dc:identifier>\n")
        append("    <dc:title>").append(escapeXml(title)).append("</dc:title>\n")
        if (author != null) {
            append("    <dc:creator>").append(escapeXml(author)).append("</dc:creator>\n")
        }
        append("    <dc:language>").append(escapeXml(language)).append("</dc:language>\n")
        if (description != null) {
            append("    <dc:description>").append(escapeXml(description)).append("</dc:description>\n")
        }
        append("""    <meta property="dcterms:modified">""").append(escapeXml(modifiedTimestamp)).append("</meta>\n")
        if (cover != null) {
            append("""    <meta name="cover" content="cover-image"/>""").append('\n')
        }
        append("  </metadata>\n")
        append("  <manifest>\n")
        append("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
        append("""    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""").append('\n')
        append("""    <item id="style" href="styles.css" media-type="text/css"/>""").append('\n')
        if (cover != null) {
            append("""    <item id="cover-image" href="${escapeXml(cover.href)}" media-type="${escapeXml(cover.mediaType)}" properties="cover-image"/>""")
                .append('\n')
        }
        for (chapter in chapters) {
            append("""    <item id="${chapter.id}" href="${chapter.filename}" media-type="application/xhtml+xml"/>""")
                .append('\n')
        }
        append("  </manifest>\n")
        append("""  <spine toc="ncx">""").append('\n')
        for (chapter in chapters) {
            append("""    <itemref idref="${chapter.id}"/>""").append('\n')
        }
        append("  </spine>\n")
        append("</package>\n")
    }

    private fun buildNavXhtml(
        language: String,
        tocHeading: String,
        chapters: List<PreparedChapter>,
    ): String = buildString {
        val escapedLang = escapeXml(language)
        val escapedHeading = escapeXml(tocHeading)
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append(
            """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="$escapedLang" lang="$escapedLang">""",
        ).append('\n')
        append("<head>\n")
        append("""  <meta charset="UTF-8"/>""").append('\n')
        append("  <title>").append(escapedHeading).append("</title>\n")
        append("""  <link rel="stylesheet" type="text/css" href="styles.css"/>""").append('\n')
        append("</head>\n")
        append("<body>\n")
        append("""  <nav epub:type="toc" id="toc" role="doc-toc">""").append('\n')
        append("    <h1>").append(escapedHeading).append("</h1>\n")
        append("    <ol>\n")
        for (chapter in chapters) {
            append("""      <li><a href="${chapter.filename}">${escapeXml(chapter.title)}</a></li>""").append('\n')
        }
        append("    </ol>\n")
        append("  </nav>\n")
        append("</body>\n")
        append("</html>\n")
    }

    private fun buildTocNcx(
        identifier: String,
        title: String,
        author: String?,
        chapters: List<PreparedChapter>,
    ): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">""").append('\n')
        append("  <head>\n")
        append("""    <meta name="dtb:uid" content="${escapeXml(identifier)}"/>""").append('\n')
        append("""    <meta name="dtb:depth" content="1"/>""").append('\n')
        append("""    <meta name="dtb:totalPageCount" content="0"/>""").append('\n')
        append("""    <meta name="dtb:maxPageNumber" content="0"/>""").append('\n')
        append("  </head>\n")
        append("  <docTitle><text>").append(escapeXml(title)).append("</text></docTitle>\n")
        if (author != null) {
            append("  <docAuthor><text>").append(escapeXml(author)).append("</text></docAuthor>\n")
        }
        append("  <navMap>\n")
        for (chapter in chapters) {
            append("""    <navPoint id="navPoint-${chapter.seq}" playOrder="${chapter.seq}">""").append('\n')
            append("      <navLabel><text>").append(escapeXml(chapter.title)).append("</text></navLabel>\n")
            append("""      <content src="${chapter.filename}"/>""").append('\n')
            append("    </navPoint>\n")
        }
        append("  </navMap>\n")
        append("</ncx>\n")
    }

    private fun buildChapterXhtml(
        language: String,
        title: String,
        rawContent: String,
    ): String = buildString {
        val escapedLang = escapeXml(language)
        val escapedTitle = escapeXml(title)
        val sanitizedBody = sanitizeMultilineXmlText(rawContent)

        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append(
            """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="$escapedLang" lang="$escapedLang">""",
        ).append('\n')
        append("<head>\n")
        append("""  <meta charset="UTF-8"/>""").append('\n')
        append("  <title>").append(escapedTitle).append("</title>\n")
        append("""  <link rel="stylesheet" type="text/css" href="styles.css"/>""").append('\n')
        append("</head>\n")
        append("<body>\n")
        append("  <h1>").append(escapedTitle).append("</h1>\n")
        for (line in sanitizedBody.split('\n')) {
            val paragraph = line.trim()
            if (paragraph.isNotEmpty()) {
                append("  <p>").append(escapeXml(paragraph)).append("</p>\n")
            }
        }
        append("</body>\n")
        append("</html>\n")
    }

    private data class PreparedChapter(
        val seq: Int,
        val id: String,
        val filename: String,
        val title: String,
        val rawContent: String,
    )

    private class ValidatedCover(
        val href: String,
        val entryPath: String,
        val mediaType: String,
        val bytes: ByteArray,
    )

    companion object {
        const val DEFAULT_MAX_CHAPTERS: Int = 5_000
        const val DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 150L * 1024 * 1024
        const val DEFAULT_MAX_FILE_BYTES: Long = 50L * 1024 * 1024
        const val DEFAULT_MAX_COVER_BYTES: Long = 5L * 1024 * 1024

        private const val DEFAULT_TITLE = "Untitled"
        private const val DEFAULT_LANGUAGE = "zh-CN"
        private const val OEBPS_DIR = "OEBPS"
        private const val OPF_PATH = "$OEBPS_DIR/content.opf"
        private const val NAV_PATH = "$OEBPS_DIR/nav.xhtml"
        private const val NCX_PATH = "$OEBPS_DIR/toc.ncx"
        private const val STYLES_PATH = "$OEBPS_DIR/styles.css"

        // Fixed deterministic DOS timestamp (2024-01-01T00:00:00Z) keeps ZIP headers clean without extra fields.
        private const val FIXED_ZIP_TIME_MILLIS: Long = 1_704_067_200_000L

        private val MODIFIED_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

        private val MIMETYPE_BYTES: ByteArray =
            EpubValidator.EXPECTED_MIMETYPE.toByteArray(StandardCharsets.US_ASCII)

        private val MIMETYPE_CRC32: Long = CRC32().apply { update(MIMETYPE_BYTES) }.value

        private val CONTAINER_XML_BYTES: ByteArray = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="$OPF_PATH" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent().plus("\n").toByteArray(StandardCharsets.UTF_8)

        private val STYLES_CSS_BYTES: ByteArray = """
            body {
              font-family: "Noto Serif CJK SC", "Songti SC", "Source Han Serif SC", Georgia, serif;
              line-height: 1.8;
              margin: 1.2em;
              color: #1f2328;
            }

            h1 {
              font-size: 1.45em;
              line-height: 1.4;
              margin: 0 0 1.2em;
              font-weight: 600;
              border-bottom: 1px solid #d8dee4;
              padding-bottom: 0.4em;
            }

            p {
              margin: 0 0 0.85em;
              text-indent: 2em;
              text-align: justify;
              overflow-wrap: break-word;
            }
        """.trimIndent().plus("\n").toByteArray(StandardCharsets.UTF_8)

        private val ALLOWED_COVER_EXT_TO_MIME = mapOf(
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "gif" to "image/gif",
            "webp" to "image/webp",
        )

        private val ALLOWED_COVER_MIME_TO_EXT = mapOf(
            "image/png" to "png",
            "image/jpeg" to "jpg",
            "image/jpg" to "jpg",
            "image/gif" to "gif",
            "image/webp" to "webp",
        )

        private val whitespaceRunRegex = Regex("""\s+""")

        internal fun sanitizeSingleLineXmlText(raw: String): String {
            val cleaned = stripInvalidXmlChars(raw, preserveLineBreaksAndTabs = false)
            return whitespaceRunRegex.replace(cleaned, " ").trim()
        }

        internal fun sanitizeMultilineXmlText(raw: String): String {
            return stripInvalidXmlChars(raw, preserveLineBreaksAndTabs = true)
        }

        /**
         * Removes XML 1.0 illegal control characters (`0x00..0x08`, `0x0B..0x0C`, `0x0E..0x1F`),
         * non-characters (`0xFFFE`, `0xFFFF`), BOM (`0xFEFF`), and unpaired UTF-16 surrogates,
         * while normalizing `\r\n` and `\r` to `\n`.
         */
        internal fun stripInvalidXmlChars(raw: String, preserveLineBreaksAndTabs: Boolean): String {
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                val code = ch.code
                when {
                    ch == '\r' -> {
                        if (i + 1 < raw.length && raw[i + 1] == '\n') {
                            i++
                        }
                        sb.append(if (preserveLineBreaksAndTabs) '\n' else ' ')
                    }
                    ch == '\n' || ch == '\t' -> {
                        sb.append(if (preserveLineBreaksAndTabs) ch else ' ')
                    }
                    code in 0x00..0x08 || code in 0x0B..0x0C || code in 0x0E..0x1F ||
                        code == 0xFFFE || code == 0xFFFF || code == 0xFEFF -> {
                        // Drop illegal XML 1.0 control chars / non-characters / BOM
                    }
                    Character.isHighSurrogate(ch) -> {
                        if (i + 1 < raw.length && Character.isLowSurrogate(raw[i + 1])) {
                            sb.append(ch)
                            sb.append(raw[i + 1])
                            i++
                        }
                    }
                    Character.isLowSurrogate(ch) -> {
                        // Drop unpaired low surrogate
                    }
                    else -> sb.append(ch)
                }
                i++
            }
            return sb.toString()
        }

        internal fun escapeXml(text: String): String {
            val sb = StringBuilder(text.length + 16)
            for (ch in text) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    '"' -> sb.append("&quot;")
                    '\'' -> sb.append("&apos;")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }
}

internal class CountingDigestOutputStream(
    private val delegate: OutputStream,
    private val maxBytes: Long,
) : OutputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var cachedSha256: String? = null
    var bytesWritten: Long = 0L
        private set

    override fun write(b: Int) {
        if (bytesWritten >= maxBytes) {
            throw BookValidationException("Archive file size exceeds limit ($maxBytes bytes)")
        }
        val byte = b.toByte()
        digest.update(byte)
        delegate.write(b)
        bytesWritten++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        if (len.toLong() > maxBytes - bytesWritten) {
            throw BookValidationException("Archive file size exceeds limit ($maxBytes bytes)")
        }
        digest.update(b, off, len)
        delegate.write(b, off, len)
        bytesWritten += len
    }

    override fun flush() {
        delegate.flush()
    }

    override fun close() {
        delegate.flush()
        delegate.close()
    }

    fun sha256Hex(): String {
        val existing = cachedSha256
        if (existing != null) return existing
        val computed = digest.digest().toHexLower()
        cachedSha256 = computed
        return computed
    }
}

internal val archiveSupportsPosix: Boolean = try {
    FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
} catch (_: Exception) {
    false
}

internal fun prepareArchiveTargetPath(targetPath: Path): Path {
    val resolved = targetPath.toAbsolutePath().normalize()
    if (Files.isDirectory(resolved)) {
        throw BookValidationException("Archive target path is a directory: $resolved")
    }
    val parent = resolved.parent
        ?: throw BookValidationException("Archive target path has no parent directory: $resolved")
    Files.createDirectories(parent)
    return resolved
}

internal fun createSiblingTempFile(targetPath: Path, prefix: String): Path {
    val parent = targetPath.parent
        ?: throw BookValidationException("Archive target path has no parent directory: $targetPath")
    return if (archiveSupportsPosix) {
        val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        Files.createTempFile(parent, prefix, ".tmp", attrs)
    } else {
        Files.createTempFile(parent, prefix, ".tmp")
    }
}

internal fun moveArchiveIntoPlace(source: Path, dest: Path) {
    try {
        Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: FileSystemException) {
        Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING)
    }
}
