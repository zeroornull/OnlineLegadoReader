package com.onlinereader.localbook

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TxtArchiveWriterTest {
    private fun withTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("online-reader-txt-writer-test")
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `writes UTF-8 TXT that re-ingests cleanly with exact title author chapter count and no duplicate headings`() {
        withTempDir { dir ->
            val output = dir.resolve("nested/export.txt")
            val storage = LocalBookStorage(dir.resolve("storage"))
            val indexService = TxtBookIndexService(storage)

            val spec = ArchiveBookSpec(
                title = "山海《行旅》",
                author = "林间作者",
                description = "一段跨章节\n的合成测试简介。",
                chapters = listOf(
                    ArchiveChapter(
                        index = 0,
                        title = "第一章 启程",
                        content = "第一章 启程\r\n\r\n微风拂过山谷。\r\n\r\n旅人点亮提灯。",
                    ),
                    ArchiveChapter(
                        index = 1,
                        title = "远行",
                        content = "远行\n清晨踏上石板路。\n野花带着露水。",
                    ),
                    ArchiveChapter(
                        index = 2,
                        title = "Chapter 3: Harbor",
                        content = "Harbor\tlights\u0000\u0007\u000B flickered.\n\nWaves kissed the pier.",
                    ),
                    ArchiveChapter(
                        index = 3,
                        title = "第4章风起",
                        content = "第4章 风起\n暮色笼罩远方。",
                    ),
                ),
            )

            val writeResult = TxtArchiveWriter().writeToFile(spec, output)
            assertEquals(output.toAbsolutePath().normalize(), writeResult.outputPath)
            assertTrue(Files.isRegularFile(output))
            assertEquals(Files.size(output), writeResult.sizeBytes)
            assertEquals(4, writeResult.chapterCount)
            assertFalse(writeResult.includedCover)

            val rawBytes = Files.readAllBytes(output)
            assertEquals(sha256(rawBytes), writeResult.sha256)
            val rawText = String(rawBytes, StandardCharsets.UTF_8)

            // Verify header format and control-character sanitization (preserving \n and \t)
            assertTrue(rawText.startsWith("《山海 行旅》\n作者：林间作者\n简介：一段跨章节 的合成测试简介。\n\n"))
            assertTrue(rawText.contains("Harbor\tlights flickered."))
            assertFalse(rawText.contains('\u0000'))
            assertFalse(rawText.contains('\u0007'))
            assertFalse(rawText.contains('\u000B'))
            assertFalse(rawText.contains('\r'))

            // Re-ingest via TxtBookIndexService (generic filename forces header-based inference)
            val ingest = indexService.ingestTxtFromFile(
                rawTempFile = output,
                originalFilename = "export.txt",
                deleteSourceOnFinish = false,
            )
            assertEquals("山海 行旅", ingest.inferredTitle)
            assertEquals("林间作者", ingest.inferredAuthor)
            assertFalse(ingest.usedFallbackChunking)
            assertEquals(5, ingest.chapterCount) // 前言 (book header) + 4 chapters

            val index = indexService.loadIndex(ingest.indexPath)
            assertEquals(
                listOf("前言", "第一章 启程", "第2章 远行", "Chapter 3: Harbor", "第4章 风起"),
                index.chapters.map { it.title },
            )

            // Verify zero duplicate heading lines inside each chapter body
            val ch1 = indexService.readChapter(ingest.bookId, 1).content
            assertEquals("第一章 启程\n\n微风拂过山谷。\n\n旅人点亮提灯。", ch1)
            val ch2 = indexService.readChapter(ingest.bookId, 2).content
            assertEquals("第2章 远行\n\n清晨踏上石板路。\n\n野花带着露水。", ch2)
            val ch3 = indexService.readChapter(ingest.bookId, 3).content
            assertEquals("Chapter 3: Harbor\n\nHarbor\tlights flickered.\n\nWaves kissed the pier.", ch3)
            val ch4 = indexService.readChapter(ingest.bookId, 4).content
            assertEquals("第4章 风起\n\n暮色笼罩远方。", ch4)
        }
    }

    @Test
    fun `omits optional author and description lines when blank`() {
        withTempDir { dir ->
            val output = dir.resolve("minimal.txt")
            val storage = LocalBookStorage(dir.resolve("storage"))
            val indexService = TxtBookIndexService(storage)

            TxtArchiveWriter().writeToFile(
                ArchiveBookSpec(
                    title = "极简书名",
                    author = "   ",
                    description = null,
                    chapters = listOf(ArchiveChapter(0, "序章", "第一句正文。")),
                ),
                output,
            )
            val text = Files.readString(output, StandardCharsets.UTF_8)
            assertEquals("《极简书名》\n\n序章\n\n第一句正文。\n", text)

            val ingest = indexService.ingestTxtFromFile(output, "minimal-export.txt", deleteSourceOnFinish = false)
            assertEquals("极简书名", ingest.inferredTitle)
            assertNull(ingest.inferredAuthor)
            assertEquals(2, ingest.chapterCount)
        }
    }

    @Test
    fun `enforces maxFileBytes maxChapters and non-empty chapters without leaking temp files`() {
        withTempDir { dir ->
            val emptyOut = dir.resolve("empty.txt")
            assertFailsWith<BookValidationException> {
                TxtArchiveWriter().writeToFile(
                    ArchiveBookSpec(title = "Empty", chapters = emptyList()),
                    emptyOut,
                )
            }
            assertFalse(Files.exists(emptyOut))

            val tooManyOut = dir.resolve("too-many.txt")
            assertFailsWith<BookValidationException> {
                TxtArchiveWriter(maxChapters = 2).writeToFile(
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

            val oversizedOut = dir.resolve("oversized.txt")
            assertFailsWith<BookValidationException> {
                TxtArchiveWriter(maxFileBytes = 128).writeToFile(
                    ArchiveBookSpec(
                        title = "Oversized",
                        chapters = listOf(ArchiveChapter(0, "第一章 长文本", "这是一段超出字节限制的正文。".repeat(20))),
                    ),
                    oversizedOut,
                )
            }
            assertFalse(Files.exists(oversizedOut))
            assertEquals(0L, Files.list(dir).use { it.count() }, "temp files leaked after maxFileBytes abort")
        }
    }
}
