package com.onlinereader.localbook

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EpubArchiveWriterTest {
    private val minimalPng: ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )
    private val minimalJpeg: ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01,
    )
    private val minimalGif: ByteArray = "GIF89a\u0001\u0000\u0001\u0000".toByteArray(StandardCharsets.ISO_8859_1)
    private val minimalWebp: ByteArray = byteArrayOf(
        'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
        0x10, 0x00, 0x00, 0x00,
        'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
    )
    private val minimalAvif: ByteArray = byteArrayOf(
        0x00, 0x00, 0x00, 0x18,
        'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(),
    )

    private fun withTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("online-reader-epub-writer-test")
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `writes valid EPUB 3 with Chinese and English chapters and PNG cover`() {
        withTempDir { dir ->
            val output = dir.resolve("nested/archive-book.epub")
            val writer = EpubArchiveWriter()
            val spec = ArchiveBookSpec(
                title = "山海星航 Star Voyage",
                author = "林间作者",
                language = "zh-CN",
                description = "一部用于验证 EPUB 3 归档的合成测试小说。",
                identifier = "urn:uuid:aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
                coverBytes = minimalPng,
                coverMediaType = "image/png",
                chapters = listOf(
                    ArchiveChapter(0, "第一章 启程", "薄雾散去，飞船驶离港口。\r\n\r\n远方的群山渐渐隐入云层。"),
                    ArchiveChapter(1, "Chapter 2: Orbit", "Engines hummed softly in the quiet bay.\n\nStars filled the viewport."),
                    ArchiveChapter(2, "第三章 归航", "灯塔的光芒穿透夜色。🧭"),
                ),
            )

            val result = writer.writeToFile(spec, output)
            assertEquals(output.toAbsolutePath().normalize(), result.outputPath)
            assertTrue(Files.isRegularFile(output))
            assertEquals(Files.size(output), result.sizeBytes)
            assertEquals(3, result.chapterCount)
            assertTrue(result.includedCover)
            val fileBytes = Files.readAllBytes(output)
            assertEquals(sha256(fileBytes), result.sha256)

            // Verify raw local file header: entry 0 MUST be uncompressed `mimetype` with zero extra bytes
            val buf = ByteBuffer.wrap(fileBytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x04034B50, buf.getInt(0))
            assertEquals(0, buf.getShort(8).toInt() and 0xFFFF, "mimetype must be STORED (method 0)")
            val expectedMime = "application/epub+zip".toByteArray(StandardCharsets.US_ASCII)
            val expectedCrc = CRC32().apply { update(expectedMime) }.value.toInt()
            assertEquals(expectedCrc, buf.getInt(14), "mimetype CRC-32 mismatch")
            assertEquals(expectedMime.size, buf.getInt(18), "mimetype compressedSize mismatch")
            assertEquals(expectedMime.size, buf.getInt(22), "mimetype uncompressedSize mismatch")
            val nameLen = buf.getShort(26).toInt() and 0xFFFF
            val extraLen = buf.getShort(28).toInt() and 0xFFFF
            assertEquals("mimetype".length, nameLen)
            assertEquals(0, extraLen, "mimetype local file header must have zero extra bytes")
            val entryName = String(fileBytes, 30, nameLen, StandardCharsets.US_ASCII)
            assertEquals("mimetype", entryName)
            val entryData = fileBytes.copyOfRange(30 + nameLen, 30 + nameLen + expectedMime.size)
            assertContentEquals(expectedMime, entryData)

            // Pass our own strict validator and metadata extractor
            val validation = EpubValidator().validate("archive-book.epub", output)
            assertEquals("application/epub+zip", validation.mimetype)
            assertEquals(10, validation.entryCount) // 6 base entries + cover + 3 chapters

            val inspection = EpubMetadataExtractor().validateAndExtract("archive-book.epub", output)
            val meta = inspection.metadata
            assertEquals("3.0", meta.epubVersion)
            assertEquals("山海星航 Star Voyage", meta.title)
            assertEquals(listOf("林间作者"), meta.authors)
            assertEquals("zh-CN", meta.language)
            assertEquals("一部用于验证 EPUB 3 归档的合成测试小说。", meta.description)
            assertEquals("urn:uuid:aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", meta.identifier)
            assertEquals("OEBPS/content.opf", meta.opfPath)
            assertEquals(3, meta.spineCount)
            assertEquals(3, meta.tocCount)
            assertEquals(listOf("第一章 启程", "Chapter 2: Orbit", "第三章 归航"), meta.toc.map { it.title })
            assertEquals(
                listOf("OEBPS/ch_0001.xhtml", "OEBPS/ch_0002.xhtml", "OEBPS/ch_0003.xhtml"),
                meta.toc.map { it.href },
            )

            val cover = assertNotNull(meta.coverImage)
            assertEquals("image/png", cover.mediaType)
            assertEquals("png", cover.extension)
            assertContentEquals(minimalPng, cover.bytes)

            // Verify OPF has EPUB 3 dcterms:modified + cover-image property + EPUB 2 cover meta, and NCX/CSS parse cleanly
            ZipFile(output.toFile(), StandardCharsets.UTF_8).use { zip ->
                val opfXml = zip.getInputStream(zip.getEntry("OEBPS/content.opf")).readAllBytes()
                val opfText = String(opfXml, StandardCharsets.UTF_8)
                assertTrue(opfText.contains("""<meta property="dcterms:modified">"""))
                assertTrue(opfText.contains("""<meta name="cover" content="cover-image"/>"""))
                assertTrue(opfText.contains("""properties="cover-image""""))
                EpubMetadataExtractor.parseXmlStrict(opfXml, "OEBPS/content.opf")

                val ncxXml = zip.getInputStream(zip.getEntry("OEBPS/toc.ncx")).readAllBytes()
                val ncxDoc = EpubMetadataExtractor.parseXmlStrict(ncxXml, "OEBPS/toc.ncx")
                assertEquals(3, ncxDoc.getElementsByTagName("navPoint").length)

                val cssText = String(zip.getInputStream(zip.getEntry("OEBPS/styles.css")).readAllBytes(), StandardCharsets.UTF_8)
                assertTrue(cssText.contains("font-family"))
            }
        }
    }

    @Test
    fun `accepts JPEG, GIF, and WebP raster covers with inferred or matching media type`() {
        val cases = listOf(
            Triple("jpeg", minimalJpeg to "image/jpeg", "jpg"),
            Triple("gif", minimalGif to null, "gif"),
            Triple("webp", minimalWebp to "image/webp", "webp"),
        )
        withTempDir { dir ->
            val writer = EpubArchiveWriter()
            val extractor = EpubMetadataExtractor()
            for ((label, coverPair, expectedExt) in cases) {
                val out = dir.resolve("cover-$label.epub")
                val result = writer.writeToFile(
                    ArchiveBookSpec(
                        title = "Cover $label",
                        coverBytes = coverPair.first,
                        coverMediaType = coverPair.second,
                        chapters = listOf(ArchiveChapter(0, "Chapter 1", "Body text.")),
                    ),
                    out,
                )
                assertTrue(result.includedCover, "expected cover to be included for $label")
                val extractedCover = assertNotNull(extractor.validateAndExtract("cover-$label.epub", out).metadata.coverImage)
                assertEquals(expectedExt, extractedCover.extension)
                assertContentEquals(coverPair.first, extractedCover.bytes)
            }
        }
    }

    @Test
    fun `escapes HTML XSS payloads and strips illegal XML 1_0 control chars`() {
        withTempDir { dir ->
            val output = dir.resolve("escaped.epub")
            val xssPayload = "<script>alert(1)</script> & < > \" '"
            val dirtyBody = buildString {
                append("安全前缀")
                append('\u0000')
                append('\u0007')
                append('\u000B')
                append('\u000C')
                append('\u000E')
                append('\u001F')
                append('\uFFFE')
                append('\uFFFF')
                append('\uD83D') // lone high surrogate
                append(" ")
                append(xssPayload)
                append(" 🧭")
                append('\n')
                append("Second <img src=x onerror=alert(2)/> line & 'quote'")
            }

            val spec = ArchiveBookSpec(
                title = "Book <Title> & \"Quotes\" 'Single'\u0000\u0007",
                author = "Author <A> & 'B'\u000B",
                language = "en",
                description = "Desc <b>bold</b> & \"more\"\u0000\u0008",
                chapters = listOf(
                    ArchiveChapter(0, "Ch <1> & <script>x</script>\u0000\u0007\u000B", dirtyBody),
                ),
            )

            EpubArchiveWriter().writeToFile(spec, output)
            val inspection = EpubMetadataExtractor().validateAndExtract("escaped.epub", output)
            assertEquals("Book <Title> & \"Quotes\" 'Single'", inspection.metadata.title)
            assertEquals("Author <A> & 'B'", inspection.metadata.primaryAuthor)
            assertEquals("Ch <1> & <script>x</script>", inspection.metadata.toc.single().title)

            ZipFile(output.toFile(), StandardCharsets.UTF_8).use { zip ->
                for (entryPath in listOf("OEBPS/content.opf", "OEBPS/nav.xhtml", "OEBPS/toc.ncx", "OEBPS/ch_0001.xhtml")) {
                    val xmlBytes = zip.getInputStream(zip.getEntry(entryPath)).readAllBytes()
                    val xmlText = String(xmlBytes, StandardCharsets.UTF_8)
                    assertFalse(xmlText.contains("<script>", ignoreCase = true), "unescaped <script> found in $entryPath")
                    assertFalse(xmlText.contains("<img ", ignoreCase = true), "unescaped <img> found in $entryPath")
                    for (illegal in listOf('\u0000', '\u0007', '\u000B', '\u000C', '\u000E', '\u001F', '\uFFFE', '\uFFFF')) {
                        assertFalse(xmlText.contains(illegal), "illegal XML char U+${illegal.code.toString(16)} in $entryPath")
                    }
                    // Must parse strictly with XML DOM parser (DTDs disallowed)
                    val doc = EpubMetadataExtractor.parseXmlStrict(xmlBytes, entryPath)
                    if (entryPath == "OEBPS/ch_0001.xhtml") {
                        assertTrue(xmlText.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
                        assertTrue(xmlText.contains("&amp; &lt; &gt; &quot; &apos;"))
                        val paragraphs = doc.getElementsByTagName("p")
                        assertEquals(2, paragraphs.length)
                        assertEquals("安全前缀 $xssPayload 🧭", paragraphs.item(0).textContent)
                        assertEquals("Second <img src=x onerror=alert(2)/> line & 'quote'", paragraphs.item(1).textContent)
                    }
                }
            }
        }
    }

    @Test
    fun `skips invalid SVG mismatched AVIF and oversized covers gracefully`() {
        val writer = EpubArchiveWriter(maxCoverBytes = 32)
        val extractor = EpubMetadataExtractor()
        val cases = listOf(
            "svg-bytes" to ("<svg onload=alert(1)/>".toByteArray() to "image/png"),
            "svg-mime" to ("<svg/>".toByteArray() to "image/svg+xml"),
            "png-with-svg-mime" to (minimalPng to "image/svg+xml"),
            "mismatched-mime" to (minimalPng to "image/jpeg"),
            "avif-not-allowed" to (minimalAvif to "image/avif"),
            "oversized" to ((minimalPng + ByteArray(64)) to "image/png"),
        )

        withTempDir { dir ->
            for ((label, coverPair) in cases) {
                val out = dir.resolve("skip-$label.epub")
                val result = writer.writeToFile(
                    ArchiveBookSpec(
                        title = "Skip $label",
                        coverBytes = coverPair.first,
                        coverMediaType = coverPair.second,
                        chapters = listOf(ArchiveChapter(0, "第一章", "正文内容。")),
                    ),
                    out,
                )
                assertFalse(result.includedCover, "expected invalid cover to be skipped for $label")
                val inspection = extractor.validateAndExtract("skip-$label.epub", out)
                assertNull(inspection.metadata.coverImage, "expected no cover in extracted EPUB for $label")
                assertEquals(1, inspection.metadata.spineCount)
            }
        }
    }

    @Test
    fun `enforces maxChapters maxTotalUncompressedBytes maxFileBytes and non-empty chapters`() {
        withTempDir { dir ->
            val emptyOut = dir.resolve("empty.epub")
            assertFailsWith<BookValidationException> {
                EpubArchiveWriter().writeToFile(
                    ArchiveBookSpec(title = "Empty", chapters = emptyList()),
                    emptyOut,
                )
            }
            assertFalse(Files.exists(emptyOut))

            val tooManyOut = dir.resolve("too-many.epub")
            val limitedChapterWriter = EpubArchiveWriter(maxChapters = 2)
            assertFailsWith<BookValidationException> {
                limitedChapterWriter.writeToFile(
                    ArchiveBookSpec(
                        title = "Too Many",
                        chapters = listOf(
                            ArchiveChapter(0, "C1", "A"),
                            ArchiveChapter(1, "C2", "B"),
                            ArchiveChapter(2, "C3", "C"),
                        ),
                    ),
                    tooManyOut,
                )
            }
            assertFalse(Files.exists(tooManyOut))

            val uncompressedOut = dir.resolve("too-uncompressed.epub")
            val limitedUncompressedWriter = EpubArchiveWriter(maxTotalUncompressedBytes = 1024)
            assertFailsWith<BookValidationException> {
                limitedUncompressedWriter.writeToFile(
                    ArchiveBookSpec(
                        title = "Too Big Uncompressed",
                        chapters = listOf(ArchiveChapter(0, "C1", "长".repeat(2_000))),
                    ),
                    uncompressedOut,
                )
            }
            assertFalse(Files.exists(uncompressedOut))

            val fileOut = dir.resolve("too-big-file.epub")
            val limitedFileWriter = EpubArchiveWriter(maxFileBytes = 512)
            assertFailsWith<BookValidationException> {
                limitedFileWriter.writeToFile(
                    ArchiveBookSpec(
                        title = "Too Big File",
                        chapters = listOf(ArchiveChapter(0, "C1", "x".repeat(5_000))),
                    ),
                    fileOut,
                )
            }
            assertFalse(Files.exists(fileOut))
            assertEquals(0L, Files.list(dir).use { it.count() }, "temp files leaked after failed archive write")
        }
    }
}
