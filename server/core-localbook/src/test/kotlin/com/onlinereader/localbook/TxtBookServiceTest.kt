package com.onlinereader.localbook

import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TxtBookServiceTest {
    private val gb18030: Charset = Charset.forName("GB18030")
    private val big5: Charset = Charset.forName("Big5")

    private fun withStorage(block: (Path, LocalBookStorage, TxtBookIndexService) -> Unit) {
        val tempDir = Files.createTempDirectory("online-reader-txt-svc-test")
        try {
            val storage = LocalBookStorage(tempDir.resolve("storage"))
            val service = TxtBookIndexService(storage)
            block(tempDir, storage, service)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `ingests UTF-8, UTF-8 BOM, UTF-16LE BOM, and UTF-16BE BOM with exact random chapter reads`() {
        val novel = buildString {
            appendLine("书名：山谷行旅")
            appendLine("作者：测试作者")
            appendLine()
            appendLine("序章 晨雾")
            appendLine("薄雾笼罩着寂静的山谷，旅人点亮提灯。🧭")
            appendLine()
            appendLine("第一章 启程")
            appendLine("清晨的微风拂过草地，他踏上向北的石板路。")
            appendLine("路边野花带着露水。")
            appendLine()
            appendLine("第二章 驿站")
            appendLine("傍晚时分，他在山脚小驿站歇脚，听风声穿过窗棂。")
            appendLine()
            appendLine("番外一 旧信")
            appendLine("数年后，一封泛黄的书信被重新开启。")
            appendLine()
            appendLine("后记")
            append("感谢阅读本合成测试样本。")
        }

        val variants = listOf(
            Triple("utf8.txt", novel.toByteArray(Charsets.UTF_8), Charsets.UTF_8.name()),
            Triple(
                "utf8-bom.txt",
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + novel.replace("\n", "\r\n").toByteArray(Charsets.UTF_8),
                Charsets.UTF_8.name(),
            ),
            Triple(
                "utf16le-bom.txt",
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + novel.replace("\n", "\r\n").toByteArray(Charsets.UTF_16LE),
                Charsets.UTF_16LE.name(),
            ),
            Triple(
                "utf16be-bom.txt",
                byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + novel.replace("\n", "\r").toByteArray(Charsets.UTF_16BE),
                Charsets.UTF_16BE.name(),
            ),
        )

        withStorage { _, storage, service ->
            for ((filename, bytes, expectedCharset) in variants) {
                val result = service.ingestTxt(
                    inputStream = ByteArrayInputStream(bytes),
                    originalFilename = filename,
                    maxBytes = 5 * 1024 * 1024,
                )
                assertEquals(expectedCharset, result.detectedCharset, "charset mismatch for $filename")
                assertEquals(sha256(bytes), result.sha256, "raw sha256 mismatch for $filename")
                assertEquals(bytes.size.toLong(), result.originalSizeBytes)
                assertEquals(6, result.chapterCount, "chapter count mismatch for $filename") // 前言 + 序章 + 1 + 2 + 番外 + 后记
                assertEquals("山谷行旅", result.inferredTitle)
                assertEquals("测试作者", result.inferredAuthor)
                assertFalse(result.usedFallbackChunking)
                assertTrue(Files.isRegularFile(result.filePath))
                assertTrue(Files.isRegularFile(result.indexPath))
                assertEquals(storage.rootPath(), result.filePath.parent)

                // Verify out-of-order O(1) random chapter reads and exact UTF-8 byte integrity
                val index = service.loadIndex(result.indexPath)
                assertEquals("UTF-8", index.normalizedCharset)
                assertFalse(Files.readString(result.filePath, Charsets.UTF_8).startsWith("\uFEFF"))

                for (chapterIdx in listOf(5, 2, 0, 4, 1, 3)) {
                    val content = service.readChapter(result.bookId, chapterIdx)
                    val meta = index.chapters[chapterIdx]
                    assertEquals(meta.title, content.title)
                    assertEquals(meta.charCount, content.content.length)
                    assertEquals(meta.byteEnd - meta.byteStart, content.content.toByteArray(Charsets.UTF_8).size.toLong())
                    assertFalse(content.content.contains("\uFFFD"), "unexpected replacement char in $filename ch $chapterIdx")
                }

                val ch0 = service.readChapter(result.bookId, 1)
                assertTrue(ch0.content.contains("🧭"), "emoji surrogate pair lost in $filename")
                assertTrue(ch0.content.startsWith("序章 晨雾"))
                val ch2 = service.readChapter(result.indexPath, 3)
                assertTrue(ch2.content.contains("听风声穿过窗棂。"))
                assertFalse(ch2.content.contains("\r"))
            }
        }
    }

    @Test
    fun `detects and normalizes GB18030 Chinese chapters with exact multi-byte random reads`() {
        val sample = buildString {
            repeat(5) { idx ->
                appendLine("第${idx + 1}章 风起青萍之末")
                appendLine("这是第${idx + 1}章的正文内容，包含简体中文标点：“山高水长，清风徐来。”")
                appendLine("夜色渐深，远处灯火明灭，一行人沿着山间小道缓缓前行。")
                appendLine()
            }
        }.repeat(4) // enough bytes for confident GB18030 detection

        val gbBytes = sample.toByteArray(gb18030)
        withStorage { _, _, service ->
            val result = service.ingestTxt(
                inputStream = ByteArrayInputStream(gbBytes),
                originalFilename = "《青萍测试》 作者：林间.txt",
                maxBytes = 5 * 1024 * 1024,
            )
            assertEquals(gb18030.name(), result.detectedCharset)
            assertEquals(20, result.chapterCount)
            assertEquals("青萍测试", result.inferredTitle)
            assertEquals("林间", result.inferredAuthor)
            assertNotEquals(result.sha256, result.normalizedSha256) // GB18030 -> UTF-8 changes bytes

            // Check random read near the end and middle
            val ch18 = service.readChapter(result.bookId, 17)
            assertEquals("第3章 风起青萍之末", ch18.title)
            assertTrue(ch18.content.contains("“山高水长，清风徐来。”"))
            assertFalse(ch18.content.contains("\uFFFD"))

            val page = service.listChapters(result.indexPath, offset = 5, limit = 7)
            assertEquals(20, page.totalChapters)
            assertEquals(5, page.offset)
            assertEquals(7, page.chapters.size)
            assertEquals(5, page.chapters.first().index)
            assertEquals(11, page.chapters.last().index)

            val tailPage = service.listChapters(result.indexPath, offset = 18, limit = 10)
            assertEquals(2, tailPage.chapters.size)

            val emptyPage = service.listChapters(result.indexPath, offset = 99, limit = 10)
            assertTrue(emptyPage.chapters.isEmpty())
        }
    }

    @Test
    fun `detects Big5 Traditional Chinese bytes cleanly`() {
        val traditional = """
            第一章 遠行
            這是一段繁體中文的測試文本，沒有任何版權內容。我們沿著石階走到山頂，看見雲海翻湧。
            第二章 燈塔
            海風輕輕吹過港口，遠處的燈塔亮起溫暖的光芒。
        """.trimIndent().repeat(15)
        val big5Bytes = traditional.toByteArray(big5)
        val detected = TxtChapterSplitter.detectCharsetFromBytes(big5Bytes)
        assertEquals(big5, detected)

        withStorage { _, _, service ->
            val result = service.ingestTxt(ByteArrayInputStream(big5Bytes), "traditional.txt", 2 * 1024 * 1024)
            assertEquals(big5.name(), result.detectedCharset)
            val ch0 = service.readChapter(result.bookId, 0)
            assertTrue(ch0.content.contains("這是一段繁體中文的測試文本"))
            assertFalse(ch0.content.contains("\uFFFD"))
        }
    }

    @Test
    fun `splits headerless TXT on paragraph boundaries within 8k-12k chars`() {
        val paragraph = "这是一段没有章节标题的合成测试段落，用来验证无标题长文本在段落边界处自动分节的能力。风吹麦浪，云卷云舒。\n"
        val sb = StringBuilder()
        var total = 0
        while (total < 32_000) {
            val block = paragraph.repeat(4) + "\n"
            sb.append(block)
            total += block.length
        }

        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        withStorage { _, _, service ->
            val result = service.ingestTxt(ByteArrayInputStream(bytes), "headerless.txt", 5 * 1024 * 1024)
            assertTrue(result.usedFallbackChunking)
            assertTrue(result.chapterCount in 3..5, "expected 3..5 chunks, got ${result.chapterCount}")

            val index = service.loadIndex(result.indexPath)
            // All non-final chunks must fall in the 8k..12k char range
            for (i in 0 until index.chapters.size - 1) {
                val meta = index.chapters[i]
                assertTrue(
                    meta.charCount in 8_000..12_000,
                    "chunk $i charCount=${meta.charCount} outside 8000..12000",
                )
                val ch = service.readChapter(result.bookId, i)
                assertEquals(meta.charCount, ch.content.length)
                assertEquals("第 ${i + 1} 节", ch.title)
                assertFalse(ch.content.startsWith("\n"))
                assertFalse(ch.content.endsWith("\n"))
            }
            // Monotonic non-overlapping offsets covering exact UTF-8 boundaries
            for (i in 1 until index.chapters.size) {
                assertTrue(index.chapters[i].byteStart >= index.chapters[i - 1].byteEnd)
            }
        }
    }

    @Test
    fun `handles English and Chinese special headings and rejects false-positive prose lines`() {
        val text = """
            
            
            Prologue: Before Dawn
            Quiet streets under silver light.

            Chapter 1: Awakening
            A bell rang three times.

            Chapter 2 - Beyond the Wall
            The gate opened slowly.

            楔子被他拔了出来。
            这句话不是标题，因为后面紧接着正文。

            第3章 这是一个非常长的测试句子，它包含了很多逗号和句号，绝对不应该被错误识别为一个新的章节标题。

            尾声 归途
            Everything settled back into peace.
        """.trimIndent()

        val bytes = text.toByteArray(Charsets.UTF_8)
        withStorage { _, _, service ->
            val result = service.ingestTxt(ByteArrayInputStream(bytes), "mixed.txt", 1024 * 1024)
            val titles = service.listChapters(result.indexPath, 0, 20).chapters.map { it.title }
            assertEquals(
                listOf("Prologue: Before Dawn", "Chapter 1: Awakening", "Chapter 2 - Beyond the Wall", "尾声 归途"),
                titles,
            )
            // Blank-only preamble before Prologue must NOT produce an empty 前言 chapter
            val ch2 = service.readChapter(result.bookId, 2)
            assertTrue(ch2.content.contains("楔子被他拔了出来。"))
            assertTrue(ch2.content.contains("绝对不应该被错误识别为一个新的章节标题。"))
        }

        // Overlong heading line (>80 chars) is rejected
        val overlong = "第一章 " + "很长的标题".repeat(25)
        assertNull(TxtChapterSplitter.matchChapterTitle(overlong))
        assertEquals(80, TxtChapterSplitter.cleanTitle(overlong, 80).length)
    }

    @Test
    fun `handles huge single-line TXT safely without unbounded buffering or oversized chunks`() {
        val hugeLine = ("这是一句没有换行的超长文本。").repeat(3_500) // ~49,000 chars on one physical line
        val bytes = hugeLine.toByteArray(Charsets.UTF_8)

        withStorage { _, _, service ->
            val result = service.ingestTxt(ByteArrayInputStream(bytes), "oneline.txt", 5 * 1024 * 1024)
            assertTrue(result.usedFallbackChunking)
            assertTrue(result.chapterCount >= 4)

            val index = service.loadIndex(result.indexPath)
            val reconstructed = StringBuilder()
            for (entry in index.chapters) {
                assertTrue(entry.charCount <= 12_000, "huge single line chunk exceeded 12k: ${entry.charCount}")
                val ch = service.readChapter(result.bookId, entry.index)
                assertEquals(entry.charCount, ch.content.length)
                assertFalse(ch.content.contains("\uFFFD"))
                reconstructed.append(ch.content)
            }
            assertEquals(hugeLine, reconstructed.toString())
        }
    }

    @Test
    fun `sub-splits a single heading chapter that exceeds maxSingleChapterChars`() {
        val text = buildString {
            appendLine("第一章 无尽之路")
            repeat(800) {
                appendLine("这一行大约有五十个字符左右，用来验证超大单章保护分片逻辑的准确性与边界完整性。")
            }
        }
        withStorage { tempDir, _, _ ->
            val storage = LocalBookStorage(tempDir.resolve("subsplit"))
            val svc = TxtBookIndexService(
                storage = storage,
                fallbackMinChunkChars = 4_000,
                fallbackTargetChunkChars = 5_000,
                fallbackMaxChunkChars = 6_000,
                maxSingleChapterChars = 10_000,
            )
            val result = svc.ingestTxt(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)), "giant-ch.txt", 5 * 1024 * 1024)
            assertTrue(result.chapterCount >= 3)
            assertEquals("第一章 无尽之路 (1)", svc.readChapter(result.bookId, 0).title)
            assertEquals("第一章 无尽之路 (2)", svc.readChapter(result.bookId, 1).title)
        }
    }

    @Test
    fun `aborts on maxBytes, rejects invalid inputs, enforces quota, and cleans up temp files`() {
        withStorage { _, storage, service ->
            val tmpDir = storage.rootPath().resolve(".tmp")

            // maxBytes abort
            val oversized = "A".repeat(2048).toByteArray(Charsets.UTF_8)
            assertFailsWith<BookValidationException> {
                service.ingestTxt(ByteArrayInputStream(oversized), "big.txt", maxBytes = 512)
            }
            assertTrue(Files.list(tmpDir).use { it.count() } == 0L, "temp files leaked after maxBytes abort")

            // Wrong extension
            assertFailsWith<BookValidationException> {
                service.ingestTxt(ByteArrayInputStream("hello".toByteArray()), "notes.md", maxBytes = 1024)
            }

            // Empty and whitespace-only TXT
            assertFailsWith<BookValidationException> {
                service.ingestTxt(ByteArrayInputStream(ByteArray(0)), "empty.txt", maxBytes = 1024)
            }
            assertFailsWith<BookValidationException> {
                service.ingestTxt(ByteArrayInputStream("   \n\t\r\n  ".toByteArray()), "blank.txt", maxBytes = 1024)
            }

            // Quota exceeded
            assertFailsWith<QuotaExceededException> {
                service.ingestTxt(
                    inputStream = ByteArrayInputStream("第一章 测试\n正文".toByteArray(Charsets.UTF_8)),
                    originalFilename = "quota.txt",
                    maxBytes = 1024 * 1024,
                    usedBytes = 100,
                    maxQuotaBytes = 110,
                )
            }
            assertTrue(Files.list(tmpDir).use { it.count() } == 0L, "temp files leaked after quota failure")
        }
    }

    @Test
    fun `rejects readChapter with indexPath outside storage root`() {
        withStorage { tempDir, _, service ->
            val outsideIdx = tempDir.resolve("outside.idx.json")
            Files.writeString(outsideIdx, "{}")
            assertFailsWith<BookValidationException> {
                service.readChapter(outsideIdx, 0)
            }
        }
    }

    @Test
    fun `ingestTxtFromFile avoids duplicate raw temp copy and honors deleteSourceOnFinish`() {
        withStorage { tempDir, storage, service ->
            val tmpDir = storage.rootPath().resolve(".tmp")
            val novel = "第一章 起点\n微风吹过山坡。\n第二章 远行\n夕阳洒在溪水上。"
            val bytes = novel.toByteArray(Charsets.UTF_8)

            // 1. deleteSourceOnFinish = false keeps source file intact
            val stagedKeep = storage.createStagingTempFile("upload-")
            Files.write(stagedKeep, bytes)
            val keepResult = service.ingestTxtFromFile(
                rawTempFile = stagedKeep,
                originalFilename = "keep.txt",
                maxBytes = 1024 * 1024,
                bookId = storage.allocateBookId(),
                usedBytes = 0L,
                maxQuotaBytes = 1024 * 1024,
                deleteSourceOnFinish = false,
            )
            assertTrue(Files.exists(stagedKeep), "source temp file should be retained when deleteSourceOnFinish=false")
            assertEquals(sha256(bytes), keepResult.sha256)
            assertEquals(2, keepResult.chapterCount)
            assertEquals("第一章 起点\n微风吹过山坡。", service.readChapter(keepResult.bookId, 0).content)
            assertTrue(
                Files.list(tmpDir).use { stream ->
                    stream.noneMatch { it.fileName.toString().startsWith("txt-raw-") }
                },
                "ingestTxtFromFile must not create a duplicate txt-raw-*.tmp copy",
            )
            Files.deleteIfExists(stagedKeep)
            assertEquals(0L, Files.list(tmpDir).use { it.count() })

            // 2. deleteSourceOnFinish = true deletes source on success
            val stagedDelete = storage.createStagingTempFile("upload-")
            Files.write(stagedDelete, bytes)
            val delResult = service.ingestTxtFromFile(
                rawTempFile = stagedDelete,
                originalFilename = "delete.txt",
                maxBytes = 1024 * 1024,
                bookId = storage.allocateBookId(),
                usedBytes = 0L,
                maxQuotaBytes = 1024 * 1024,
                deleteSourceOnFinish = true,
            )
            assertFalse(Files.exists(stagedDelete), "source temp file should be deleted when deleteSourceOnFinish=true")
            assertEquals(0L, Files.list(tmpDir).use { it.count() })
            assertEquals("第二章 远行\n夕阳洒在溪水上。", service.readChapter(delResult.bookId, 1).content)

            // 3. deleteSourceOnFinish = true deletes source on validation/quota errors
            val stagedOverQuota = storage.createStagingTempFile("upload-")
            Files.write(stagedOverQuota, bytes)
            assertFailsWith<QuotaExceededException> {
                service.ingestTxtFromFile(
                    rawTempFile = stagedOverQuota,
                    originalFilename = "quota.txt",
                    maxBytes = 1024 * 1024,
                    usedBytes = 50,
                    maxQuotaBytes = 60,
                    deleteSourceOnFinish = true,
                )
            }
            assertFalse(Files.exists(stagedOverQuota))
            assertEquals(0L, Files.list(tmpDir).use { it.count() })

            val stagedOversized = storage.createStagingTempFile("upload-")
            Files.write(stagedOversized, bytes)
            assertFailsWith<BookValidationException> {
                service.ingestTxtFromFile(
                    rawTempFile = stagedOversized,
                    originalFilename = "big.txt",
                    maxBytes = 8,
                    deleteSourceOnFinish = true,
                )
            }
            assertFalse(Files.exists(stagedOversized))

            // 4. Rejects non-existent path and symlink (best-effort on Windows)
            assertFailsWith<BookValidationException> {
                service.ingestTxtFromFile(
                    rawTempFile = tempDir.resolve("does-not-exist.txt"),
                    originalFilename = "missing.txt",
                    maxBytes = 1024,
                    deleteSourceOnFinish = true,
                )
            }
            val outsideFile = tempDir.resolve("outside.txt")
            Files.write(outsideFile, bytes)
            val linkPath = tmpDir.resolve("link-upload.tmp")
            val symlinkCreated = try {
                Files.createSymbolicLink(linkPath, outsideFile)
                true
            } catch (_: Exception) {
                false
            }
            if (symlinkCreated) {
                assertFailsWith<BookValidationException> {
                    service.ingestTxtFromFile(
                        rawTempFile = linkPath,
                        originalFilename = "symlink.txt",
                        maxBytes = 1024 * 1024,
                        deleteSourceOnFinish = true,
                    )
                }
                assertTrue(Files.exists(outsideFile), "must never delete symlink target")
                assertFalse(Files.exists(linkPath))
            }
        }
    }

    @Test
    fun `falls back cleanly when TXT exceeds maxChapters or maxIndexBytes and rejects impossible caps`() {
        withStorage { _, storage, _ ->
            // 1. Validate constructor rejects maxIndexBytes >= loadIndex read cap (32 MB) and non-positive maxChapters
            assertFailsWith<IllegalArgumentException> {
                TxtBookIndexService(storage = storage, maxChapters = 0)
            }
            assertFailsWith<IllegalArgumentException> {
                TxtBookIndexService(storage = storage, maxIndexBytes = TxtBookIndexService.MAX_LOADABLE_INDEX_BYTES)
            }

            // 2. Spammy 1-line headings exceeding maxChapters fall back to paragraph-boundary chunking
            val spamLines = buildString {
                repeat(200) { idx ->
                    appendLine("第${idx + 1}章 短标题")
                }
            }
            val spamBytes = spamLines.toByteArray(Charsets.UTF_8)
            val chapterCappedSvc = TxtBookIndexService(
                storage = storage,
                maxChapters = 25,
                maxIndexBytes = 1024L * 1024L,
            )
            val capResult = chapterCappedSvc.ingestTxt(ByteArrayInputStream(spamBytes), "spam-chapters.txt", 5 * 1024 * 1024)
            assertTrue(capResult.usedFallbackChunking, "expected fallback chunking when headings exceed maxChapters")
            assertTrue(capResult.chapterCount in 1..25)
            assertTrue(Files.size(capResult.indexPath) <= 1024L * 1024L)
            val loadedCapIndex = chapterCappedSvc.loadIndex(capResult.indexPath)
            assertTrue(loadedCapIndex.usedFallbackChunking)
            val firstChunk = chapterCappedSvc.readChapter(capResult.bookId, 0)
            assertTrue(firstChunk.content.contains("第1章 短标题"))
            assertTrue(firstChunk.content.contains("第200章 短标题"))

            // 3. Headings fit maxChapters, but serialized .idx.json exceeds maxIndexBytes -> falls back cleanly
            val longTitleSpam = buildString {
                repeat(30) { idx ->
                    appendLine("第${idx + 1}章 " + "长".repeat(40))
                }
            }
            val sizeCappedSvc = TxtBookIndexService(
                storage = storage,
                maxChapters = 1_000,
                maxIndexBytes = 1_500L,
            )
            val sizeResult = sizeCappedSvc.ingestTxt(
                ByteArrayInputStream(longTitleSpam.toByteArray(Charsets.UTF_8)),
                "spam-index-bytes.txt",
                5 * 1024 * 1024,
            )
            assertTrue(sizeResult.usedFallbackChunking, "expected fallback chunking when headings exceed maxIndexBytes")
            assertTrue(Files.size(sizeResult.indexPath) <= 1_500L)
            val loadedSizeIndex = sizeCappedSvc.loadIndex(sizeResult.indexPath)
            assertTrue(loadedSizeIndex.usedFallbackChunking)
            assertTrue(sizeCappedSvc.readChapter(sizeResult.bookId, 0).content.contains("第1章"))

            // 4. Default maxChapters (50_000) tripped by 55_000 1-line headings -> fallback keeps .idx.json tiny and readable
            val hugeSpam = buildString {
                repeat(55_000) { idx ->
                    appendLine("第${idx + 1}章")
                }
            }.toByteArray(Charsets.UTF_8)
            val defaultSvc = TxtBookIndexService(storage = storage)
            val hugeResult = defaultSvc.ingestTxt(ByteArrayInputStream(hugeSpam), "55k-headings.txt", 10 * 1024 * 1024)
            assertTrue(hugeResult.usedFallbackChunking)
            assertTrue(hugeResult.chapterCount <= TxtBookIndexService.DEFAULT_MAX_CHAPTERS)
            assertTrue(Files.size(hugeResult.indexPath) <= TxtBookIndexService.DEFAULT_MAX_INDEX_BYTES)
            val lastChunk = defaultSvc.readChapter(hugeResult.bookId, hugeResult.chapterCount - 1)
            assertTrue(lastChunk.content.contains("第55000章"))

            // 5. Impossible cap where even fallback chunking cannot fit -> throws BookValidationException with no leaks
            val impossibleSvc = TxtBookIndexService(
                storage = storage,
                fallbackMinChunkChars = 100,
                fallbackTargetChunkChars = 120,
                fallbackMaxChunkChars = 150,
                maxChapters = 2,
                maxIndexBytes = 1024L * 1024L,
            )
            val tmpDir = storage.rootPath().resolve(".tmp")
            val manyChars = "普通正文句子。".repeat(200).toByteArray(Charsets.UTF_8)
            assertFailsWith<BookValidationException> {
                impossibleSvc.ingestTxt(ByteArrayInputStream(manyChars), "impossible.txt", 5 * 1024 * 1024)
            }
            assertEquals(0L, Files.list(tmpDir).use { it.count() })
        }
    }

    @Test
    fun `infers standalone book-title brackets in preamble while ignoring prose mentions and preserving explicit headers`() {
        withStorage { _, _, service ->
            // 1. Standalone 《书名》 in preamble
            val standalone = """
                《星海漫游手记》

                第一章 启航
                飞船缓缓离开港口。
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val r1 = service.ingestTxt(ByteArrayInputStream(standalone), "raw-upload-01.txt", 1024 * 1024)
            assertEquals("星海漫游手记", r1.inferredTitle)
            assertNull(r1.inferredAuthor)

            // 2. Standalone 《书名》 with trailing 作者：... (and full-width space / English by variants)
            val withAuthor = """
                《云巅手记》 作者：李四

                第一章 云海
                清晨的山顶一片雪白。
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val r2 = service.ingestTxt(ByteArrayInputStream(withAuthor), "raw-upload-02.txt", 1024 * 1024)
            assertEquals("云巅手记", r2.inferredTitle)
            assertEquals("李四", r2.inferredAuthor)

            val withFullWidthAndBy = """
                《Star Voyage》 by Jane Doe

                Chapter 1 Launch
                Engines warmed up silently.
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val r2b = service.ingestTxt(ByteArrayInputStream(withFullWidthAndBy), "raw-upload-02b.txt", 1024 * 1024)
            assertEquals("Star Voyage", r2b.inferredTitle)
            assertEquals("Jane Doe", r2b.inferredAuthor)

            val withFullWidthSpaceAuthor = """
                　　《雾岛档案》　作者：王五

                第一章 登陆
                雾气弥漫在码头上。
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val r2c = service.ingestTxt(ByteArrayInputStream(withFullWidthSpaceAuthor), "raw-upload-02c.txt", 1024 * 1024)
            assertEquals("雾岛档案", r2c.inferredTitle)
            assertEquals("王五", r2c.inferredAuthor)

            // 3. Prose sentences mentioning 《...》 or trailing punctuation are NOT mistaken for the book title
            val proseSentence = """
                他想起去年读过的《旧梦》这本书，不禁叹了口气。
                《旧梦》是一本好书。

                第一章 往事
                雨滴敲打着窗棂。
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val r3 = service.ingestTxt(ByteArrayInputStream(proseSentence), "fallback-stem.txt", 1024 * 1024)
            assertEquals("fallback-stem", r3.inferredTitle)
            assertNull(r3.inferredAuthor)

            // Overlong (>80 chars) standalone 《...》 is rejected
            val overlongTitle = "《" + "长".repeat(81) + "》\n\n第一章 开头\n正文内容。"
            val r3b = service.ingestTxt(ByteArrayInputStream(overlongTitle.toByteArray(Charsets.UTF_8)), "overlong-fallback.txt", 1024 * 1024)
            assertEquals("overlong-fallback", r3b.inferredTitle)

            // Standalone 《...》 after the first 12 non-empty preamble lines is ignored
            val lateTitle = buildString {
                repeat(12) { idx -> appendLine("这是第${idx + 1}行普通前言说明文字。") }
                appendLine("《太晚出现的书名》")
                appendLine("第一章 开始")
                appendLine("正文内容。")
            }
            val r3c = service.ingestTxt(ByteArrayInputStream(lateTitle.toByteArray(Charsets.UTF_8)), "late-fallback.txt", 1024 * 1024)
            assertEquals("late-fallback", r3c.inferredTitle)

            // 4. Explicit 书名：... / Title: ... beats standalone 《...》 even when 《...》 comes first or filename has 《...》
            val explicitBeatsStandalone = """
                《只是引用书名》
                书名：真正的书名
                作者：真正作者

                第一章 序曲
                灯光亮起。
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val r4 = service.ingestTxt(ByteArrayInputStream(explicitBeatsStandalone), "《文件名旧名》 作者：文件作者.txt", 1024 * 1024)
            assertEquals("真正的书名", r4.inferredTitle)
            assertEquals("真正作者", r4.inferredAuthor)

            val explicitEnglishBeatsStandalone = """
                《Reference》
                Title: Official Book Title
                Author: Real Author

                Chapter 1 Start
                Text here.
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val r4b = service.ingestTxt(ByteArrayInputStream(explicitEnglishBeatsStandalone), "other.txt", 1024 * 1024)
            assertEquals("Official Book Title", r4b.inferredTitle)
            assertEquals("Real Author", r4b.inferredAuthor)
        }
    }
}
