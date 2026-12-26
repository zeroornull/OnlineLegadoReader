package com.onlinereader.localbook

import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LocalBookTests {
    @Test
    fun `detects GB18030 and UTF-8 charsets and splits TXT chapters via streaming`() {
        val tempDir = Files.createTempDirectory("online-reader-txt-test")
        try {
            val novelText = """
                简介：测试小说，无任何版权内容。

                第一章 启程
                清晨的微风拂过山谷，少年背起行囊踏上旅途。
                路边草叶上还挂着露珠。

                第二章 驿站
                傍晚时分，他来到山脚的小驿站歇脚。
            """.trimIndent()

            val utf8File = tempDir.resolve("sample-utf8.txt")
            Files.write(utf8File, novelText.toByteArray(Charsets.UTF_8))
            assertEquals(Charsets.UTF_8, TxtChapterSplitter.detectCharset(utf8File))

            val chapters = TxtChapterSplitter.indexChapters(utf8File, Charsets.UTF_8)
            assertEquals(3, chapters.size) // 前言 + 第一章 + 第二章
            assertEquals("前言", chapters[0].title)
            assertEquals("第一章 启程", chapters[1].title)
            assertEquals("第二章 驿站", chapters[2].title)

            val ch2 = TxtChapterSplitter.readChapter(utf8File, Charsets.UTF_8, chapters[2])
            assertTrue(ch2.contains("小驿站歇脚"))

            // GB18030 / GBK detection
            val gbkFile = tempDir.resolve("sample-gbk.txt")
            val gb18030 = Charset.forName("GB18030")
            Files.write(gbkFile, novelText.repeat(20).toByteArray(gb18030))
            val detectedGbk = TxtChapterSplitter.detectCharset(gbkFile)
            assertEquals(gb18030, detectedGbk)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `accepts valid minimal EPUB and rejects invalid extensions, bad magic, Zip Slip, and Zip Bomb`() {
        val tempDir = Files.createTempDirectory("online-reader-epub-test")
        try {
            val validator = EpubValidator(
                maxFileBytes = 10 * 1024 * 1024,
                maxEntries = 100,
                maxUncompressedBytes = 2 * 1024 * 1024,
                maxCompressionRatio = 50.0,
            )

            // 1. Valid minimal EPUB
            val validEpub = tempDir.resolve("valid.epub")
            createZip(
                validEpub,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to "<container version='1.0'/>".toByteArray(Charsets.UTF_8),
                    "OEBPS/ch1.xhtml" to "<html><body>Hello</body></html>".toByteArray(Charsets.UTF_8),
                ),
            )
            val result = validator.validate("valid.epub", validEpub)
            assertEquals(3, result.entryCount)
            assertEquals("application/epub+zip", result.mimetype)

            // 2. Wrong extension
            assertFailsWith<BookValidationException> {
                validator.validate("book.pdf", validEpub)
            }

            // 3. Bad magic bytes
            val fakeEpub = tempDir.resolve("fake.epub")
            Files.writeString(fakeEpub, "NOT A ZIP FILE")
            assertFailsWith<BookValidationException> {
                validator.validate("fake.epub", fakeEpub)
            }

            // 4. Zip Slip traversal
            val slipEpub = tempDir.resolve("slip.epub")
            createZip(
                slipEpub,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "../evil.txt" to "pwn".toByteArray(Charsets.UTF_8),
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("slip.epub", slipEpub)
            }

            // 5. Zip Bomb (highly compressible zero payload exceeding maxUncompressedBytes)
            val bombEpub = tempDir.resolve("bomb.epub")
            val payload = ByteArray(3 * 1024 * 1024) // 3MB of zeros compresses to ~3KB
            createZip(
                bombEpub,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to "<container/>".toByteArray(Charsets.UTF_8),
                    "OEBPS/bomb.xhtml" to payload,
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("bomb.epub", bombEpub)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun createZip(dest: Path, entries: List<Pair<String, ByteArray>>) {
        ZipOutputStream(Files.newOutputStream(dest)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }
}
