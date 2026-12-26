package com.onlinereader.localbook

import java.io.ByteArrayInputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalBookStorageTest {
    private fun withStorage(block: (Path, LocalBookStorage) -> Unit) {
        val tempDir = Files.createTempDirectory("online-reader-storage-test")
        try {
            block(tempDir, LocalBookStorage(tempDir.resolve("books")))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `rejects path traversal, arbitrary filenames, and symlink escapes`() {
        withStorage { tempDir, storage ->
            val validId = storage.allocateBookId()
            assertTrue(storage.isValidBookId(validId))
            assertEquals(storage.rootPath().resolve("$validId.txt"), storage.resolveSafe("$validId.txt"))
            assertEquals(storage.rootPath().resolve("$validId.idx.json"), storage.resolveSafe("$validId.idx.json"))
            assertEquals(storage.rootPath().resolve("$validId.cover.png"), storage.resolveSafe("$validId.cover.png"))

            val badTokens = listOf(
                "../$validId.txt",
                "sub/$validId.txt",
                "books.txt",
                "$validId.exe",
                "$validId.cover.svg",
                "${validId.uppercase()}.txt",
                "$validId.txt\u0000.jpg",
                "..\\$validId.txt",
                "",
            )
            for (bad in badTokens) {
                assertFailsWith<BookValidationException>("expected rejection for $bad") {
                    storage.resolveSafe(bad)
                }
            }

            // Symlink escape test (best effort on Windows without Developer Mode / admin privileges)
            val outsideFile = tempDir.resolve("outside.txt")
            Files.writeString(outsideFile, "secret")
            val linkId = storage.allocateBookId()
            val linkPath = storage.rootPath().resolve("$linkId.txt")
            val symlinkCreated = try {
                Files.createSymbolicLink(linkPath, outsideFile)
                true
            } catch (_: Exception) {
                false
            }
            if (symlinkCreated) {
                assertFailsWith<BookValidationException> {
                    storage.resolveSafe("$linkId.txt")
                }
                assertFailsWith<BookValidationException> {
                    storage.deleteBookFiles("$linkId.txt")
                }
                assertTrue(Files.exists(outsideFile))
            }
        }
    }

    @Test
    fun `enforces per-user quota safely including boundary and overflow cases`() {
        withStorage { _, storage ->
            storage.checkUserQuota(usedBytes = 100, incomingBytes = 50, maxQuotaBytes = 150) // exact fit
            storage.checkUserQuota(usedBytes = 150, incomingBytes = 0, maxQuotaBytes = 150) // 0-byte allowed at cap

            assertFailsWith<QuotaExceededException> {
                storage.checkUserQuota(usedBytes = 100, incomingBytes = 51, maxQuotaBytes = 150)
            }
            assertFailsWith<QuotaExceededException> {
                storage.checkUserQuota(usedBytes = Long.MAX_VALUE - 5, incomingBytes = 10, maxQuotaBytes = Long.MAX_VALUE)
            }
            assertFailsWith<QuotaExceededException> {
                storage.checkUserQuota(usedBytes = 0, incomingBytes = 1, maxQuotaBytes = 0)
            }
            assertFailsWith<BookValidationException> {
                storage.checkUserQuota(usedBytes = -1, incomingBytes = 10, maxQuotaBytes = 100)
            }
            assertFailsWith<BookValidationException> {
                storage.checkUserQuota(usedBytes = 10, incomingBytes = -1, maxQuotaBytes = 100)
            }
        }
    }

    @Test
    fun `streams upload with SHA-256, cleans up temp files on failure, and deletes book plus sidecars`() {
        withStorage { _, storage ->
            val tmpDir = storage.rootPath().resolve(".tmp")
            val payload = "Hello Local Book Storage 中文".toByteArray(Charsets.UTF_8)

            val stored = storage.storeFromStream(
                inputStream = ByteArrayInputStream(payload),
                extension = "txt",
                maxBytes = 1024,
            )
            assertEquals(sha256(payload), stored.sha256)
            assertEquals(payload.size.toLong(), stored.sizeBytes)
            assertTrue(Files.isRegularFile(stored.absolutePath))

            // Sidecars: index + cover
            val idxName = storage.indexFilename(stored.bookId)
            val coverBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val idxPath = storage.storeSidecarBytes(idxName, "{}".toByteArray())
            val coverPath = storage.storeCoverBytes(stored.bookId, "png", coverBytes)
            assertTrue(Files.exists(idxPath))
            assertTrue(Files.exists(coverPath))

            // Another book must NOT be deletable via extraSidecars
            val other = storage.storeFromStream(ByteArrayInputStream("other".toByteArray()), "txt", 1024)
            assertFailsWith<BookValidationException> {
                storage.deleteBookFiles(stored.storedFilename, extraSidecars = listOf(other.storedFilename))
            }
            assertTrue(Files.exists(stored.absolutePath))
            assertTrue(Files.exists(other.absolutePath))

            // Delete cleans up book + index + cover, leaves other book untouched
            val deleted = storage.deleteBookFiles(stored.storedFilename)
            assertEquals(stored.bookId, deleted.bookId)
            assertEquals(3, deleted.deletedCount)
            assertFalse(Files.exists(stored.absolutePath))
            assertFalse(Files.exists(idxPath))
            assertFalse(Files.exists(coverPath))
            assertTrue(Files.exists(other.absolutePath))

            // Validator failure cleans up staging temp file
            assertFailsWith<BookValidationException> {
                storage.storeFromStream(
                    inputStream = ByteArrayInputStream(payload),
                    extension = "epub",
                    maxBytes = 1024,
                    validator = { throw BookValidationException("boom") },
                )
            }
            assertEquals(0L, Files.list(tmpDir).use { it.count() })

            // maxBytes abort cleans up staging temp file
            assertFailsWith<BookValidationException> {
                storage.storeFromStream(
                    inputStream = ByteArrayInputStream(ByteArray(2048)),
                    extension = "txt",
                    maxBytes = 100,
                )
            }
            assertEquals(0L, Files.list(tmpDir).use { it.count() })

            // deleteBookById works on remaining book
            assertEquals(1, storage.deleteBookById(other.bookId).deletedCount)
            assertFalse(Files.exists(other.absolutePath))
        }
    }

    @Test
    fun `creates staging temp files inside storage dot-tmp with safe prefix validation`() {
        withStorage { _, storage ->
            val tmpDir = storage.rootPath().resolve(".tmp")
            val staged = storage.createStagingTempFile("upload-")
            try {
                assertTrue(Files.isRegularFile(staged))
                assertEquals(tmpDir, staged.parent)
                assertTrue(staged.fileName.toString().startsWith("upload-"))
                assertTrue(staged.fileName.toString().endsWith(".tmp"))

                val supportsPosix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
                if (supportsPosix) {
                    assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(tmpDir)))
                    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(staged)))
                }
            } finally {
                Files.deleteIfExists(staged)
            }

            val badPrefixes = listOf("", "ab", "../evil-", "sub/dir-", "a\\b-", "bad..pre-", "bad prefix-")
            for (prefix in badPrefixes) {
                assertFailsWith<BookValidationException>("expected rejection for prefix '$prefix'") {
                    storage.createStagingTempFile(prefix)
                }
            }
        }
    }

    @Test
    fun `parses HTTP Range headers safely and reads exact byte slices`() {
        assertEquals(RangeParseResult.NoRange, HttpRangeParser.parseSingleRange(null, 100))
        assertEquals(RangeParseResult.NoRange, HttpRangeParser.parseSingleRange("   ", 100))

        val explicit = HttpRangeParser.parseSingleRange("bytes=0-9", 100) as RangeParseResult.Satisfiable
        assertEquals(0L, explicit.range.start)
        assertEquals(9L, explicit.range.endInclusive)
        assertEquals(10L, explicit.range.contentLength)
        assertEquals("bytes 0-9/100", explicit.range.contentRangeHeader)

        val clamped = HttpRangeParser.parseSingleRange("bytes=90-999", 100) as RangeParseResult.Satisfiable
        assertEquals(90L, clamped.range.start)
        assertEquals(99L, clamped.range.endInclusive)

        val openEnded = HttpRangeParser.parseSingleRange("bytes=50-", 100) as RangeParseResult.Satisfiable
        assertEquals(50L, openEnded.range.start)
        assertEquals(99L, openEnded.range.endInclusive)

        val suffix = HttpRangeParser.parseSingleRange("bytes=-15", 100) as RangeParseResult.Satisfiable
        assertEquals(85L, suffix.range.start)
        assertEquals(99L, suffix.range.endInclusive)

        val suffixClamped = HttpRangeParser.parseSingleRange("bytes=-500", 100) as RangeParseResult.Satisfiable
        assertEquals(0L, suffixClamped.range.start)
        assertEquals(99L, suffixClamped.range.endInclusive)

        val invalidHeaders = listOf(
            "bytes=-",
            "bytes=-0",
            "bytes=100-120",
            "bytes=100-",
            "bytes=20-10",
            "bytes=0-1, 3-4",
            "items=0-1",
            "bytes=999999999999999999999999-",
        )
        for (header in invalidHeaders) {
            assertTrue(
                HttpRangeParser.parseSingleRange(header, 100) is RangeParseResult.Unsatisfiable,
                "expected Unsatisfiable for $header",
            )
        }
        assertTrue(HttpRangeParser.parseSingleRange("bytes=0-1", 0) is RangeParseResult.Unsatisfiable)

        withStorage { _, storage ->
            val data = "0123456789ABCDEF".toByteArray(Charsets.US_ASCII)
            val stored = storage.storeFromStream(ByteArrayInputStream(data), "txt", 1024)
            val range = (HttpRangeParser.parseSingleRange("bytes=4-9", data.size.toLong()) as RangeParseResult.Satisfiable).range
            assertContentEquals("456789".toByteArray(Charsets.US_ASCII), storage.readByteRange(stored.storedFilename, range))
            assertFailsWith<BookValidationException> {
                storage.readByteRange(stored.storedFilename, range, maxSliceBytes = 3)
            }
        }
    }
}
