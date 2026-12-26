package com.onlinereader.localbook

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EpubValidationAndMetadataTest {
    private val minimalPng: ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )
    private val minimalJpeg: ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01,
    )

    private val defaultContainerXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent()

    private fun withTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("online-reader-epub-meta-test")
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun createZip(dest: Path, entries: List<Pair<String, ByteArray>>, compressionLevel: Int = Deflater.DEFAULT_COMPRESSION) {
        ZipOutputStream(Files.newOutputStream(dest)).use { zos ->
            zos.setLevel(compressionLevel)
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun buildEpub3(dest: Path, coverBytes: ByteArray = minimalPng, coverMime: String = "image/png") {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="other-id">urn:example:alt</dc:identifier>
                <dc:identifier id="uid">urn:uuid:11111111-2222-3333-4444-555555555555</dc:identifier>
                <dc:title>Synthetic Horizon</dc:title>
                <dc:creator>Author One</dc:creator>
                <dc:creator>Author Two</dc:creator>
                <dc:language>en</dc:language>
                <dc:description>&lt;p&gt;A &lt;b&gt;synthetic&lt;/b&gt; test book.&lt;/p&gt;</dc:description>
              </metadata>
              <manifest>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="cover-img" href="images/cover.png" media-type="$coverMime" properties="cover-image"/>
                <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="ch1"/>
                <itemref idref="ch2"/>
              </spine>
            </package>
        """.trimIndent()

        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <body>
                <nav epub:type="toc">
                  <ol>
                    <li>
                      <a href="text/ch1.xhtml">Part I</a>
                      <ol>
                        <li><a href="text/ch1.xhtml#s1">Scene One</a></li>
                      </ol>
                    </li>
                    <li><a href="text/ch2.xhtml">Part II</a></li>
                    <li><a href="javascript:alert(1)">Bad Link</a></li>
                  </ol>
                </nav>
              </body>
            </html>
        """.trimIndent()

        createZip(
            dest,
            listOf(
                "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                "OEBPS/content.opf" to opf.toByteArray(Charsets.UTF_8),
                "OEBPS/nav.xhtml" to nav.toByteArray(Charsets.UTF_8),
                "OEBPS/images/cover.png" to coverBytes,
                "OEBPS/text/ch1.xhtml" to "<html><body>Chapter 1</body></html>".toByteArray(Charsets.UTF_8),
                "OEBPS/text/ch2.xhtml" to "<html><body>Chapter 2</body></html>".toByteArray(Charsets.UTF_8),
            ),
        )
    }

    private fun buildEpub2(dest: Path) {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="bookid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="bookid">isbn:0000000000</dc:identifier>
                <dc:title>山海测试卷</dc:title>
                <dc:creator>合成作者</dc:creator>
                <dc:language>zh-CN</dc:language>
                <dc:description>EPUB 2 合成测试简介。</dc:description>
                <meta name="cover" content="my-cover"/>
              </metadata>
              <manifest>
                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="my-cover" href="cover.jpg" media-type="image/jpeg"/>
                <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine toc="ncx">
                <itemref idref="c1"/>
                <itemref idref="c2"/>
              </spine>
            </package>
        """.trimIndent()

        val ncx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
              <navMap>
                <navPoint id="np-1" playOrder="1">
                  <navLabel><text>第一卷 启程</text></navLabel>
                  <content src="ch1.xhtml"/>
                  <navPoint id="np-1-1" playOrder="2">
                    <navLabel><text>第一节 山谷</text></navLabel>
                    <content src="ch1.xhtml#valley"/>
                  </navPoint>
                </navPoint>
                <navPoint id="np-2" playOrder="3">
                  <navLabel><text>第二卷 远方</text></navLabel>
                  <content src="ch2.xhtml"/>
                </navPoint>
              </navMap>
            </ncx>
        """.trimIndent()

        createZip(
            dest,
            listOf(
                "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                "OEBPS/content.opf" to opf.toByteArray(Charsets.UTF_8),
                "OEBPS/toc.ncx" to ncx.toByteArray(Charsets.UTF_8),
                "OEBPS/cover.jpg" to minimalJpeg,
                "OEBPS/ch1.xhtml" to "<html><body>第一章</body></html>".toByteArray(Charsets.UTF_8),
                "OEBPS/ch2.xhtml" to "<html><body>第二章</body></html>".toByteArray(Charsets.UTF_8),
            ),
        )
    }

    @Test
    fun `extracts metadata, nested nav TOC, and PNG cover from synthetic EPUB 3`() {
        withTempDir { dir ->
            val epub = dir.resolve("book3.epub")
            buildEpub3(epub)
            val extractor = EpubMetadataExtractor()
            val inspection = extractor.validateAndExtract("book3.epub", epub)

            assertEquals("application/epub+zip", inspection.validation.mimetype)
            assertEquals(7, inspection.validation.entryCount)

            val meta = inspection.metadata
            assertEquals("3.0", meta.epubVersion)
            assertEquals("Synthetic Horizon", meta.title)
            assertEquals(listOf("Author One", "Author Two"), meta.authors)
            assertEquals("Author One", meta.primaryAuthor)
            assertEquals("en", meta.language)
            assertEquals("urn:uuid:11111111-2222-3333-4444-555555555555", meta.identifier)
            assertEquals("A synthetic test book.", meta.description)
            assertEquals("OEBPS/content.opf", meta.opfPath)
            assertEquals(2, meta.spineCount)
            assertEquals(4, meta.tocCount)
            assertEquals(4, meta.chapterCount)

            assertEquals("Part I", meta.toc[0].title)
            assertEquals("OEBPS/text/ch1.xhtml", meta.toc[0].href)
            assertEquals("Scene One", meta.toc[0].children[0].title)
            assertEquals("OEBPS/text/ch1.xhtml#s1", meta.toc[0].children[0].href)
            assertEquals(1, meta.toc[0].children[0].level)
            // javascript: href must be stripped
            assertEquals("", meta.toc[2].href)

            val flat = meta.flattenToc()
            assertEquals(4, flat.size)
            assertTrue(flat.all { it.children.isEmpty() })

            val cover = assertNotNull(meta.coverImage)
            assertEquals("OEBPS/images/cover.png", cover.entryPath)
            assertEquals("image/png", cover.mediaType)
            assertEquals("png", cover.extension)
            assertContentEquals(minimalPng, cover.bytes)
        }
    }

    @Test
    fun `extracts metadata, nested NCX TOC, and JPEG cover from synthetic EPUB 2`() {
        withTempDir { dir ->
            val epub = dir.resolve("book2.epub")
            buildEpub2(epub)
            val inspection = EpubMetadataExtractor().validateAndExtract("book2.epub", epub)

            val meta = inspection.metadata
            assertEquals("2.0", meta.epubVersion)
            assertEquals("山海测试卷", meta.title)
            assertEquals(listOf("合成作者"), meta.authors)
            assertEquals("zh-CN", meta.language)
            assertEquals("isbn:0000000000", meta.identifier)
            assertEquals("EPUB 2 合成测试简介。", meta.description)
            assertEquals(3, meta.tocCount)
            assertEquals("第一卷 启程", meta.toc[0].title)
            assertEquals("OEBPS/ch1.xhtml", meta.toc[0].href)
            assertEquals("第一节 山谷", meta.toc[0].children[0].title)
            assertEquals("OEBPS/ch1.xhtml#valley", meta.toc[0].children[0].href)

            val cover = assertNotNull(meta.coverImage)
            assertEquals("jpg", cover.extension)
            assertEquals("image/jpeg", cover.mediaType)
            assertContentEquals(minimalJpeg, cover.bytes)
        }
    }

    @Test
    fun `rejects spoofed SVG or HTML cover and omits oversized cover safely`() {
        withTempDir { dir ->
            val spoofed = dir.resolve("spoofed.epub")
            buildEpub3(spoofed, coverBytes = "<svg onload=alert(1)/>".toByteArray(), coverMime = "image/png")
            assertNull(EpubMetadataExtractor().validateAndExtract("spoofed.epub", spoofed).metadata.coverImage)

            val svgDeclared = dir.resolve("svg.epub")
            buildEpub3(svgDeclared, coverBytes = "<svg/>".toByteArray(), coverMime = "image/svg+xml")
            assertNull(EpubMetadataExtractor().validateAndExtract("svg.epub", svgDeclared).metadata.coverImage)

            val bigCover = dir.resolve("big-cover.epub")
            buildEpub3(bigCover, coverBytes = minimalPng + ByteArray(200), coverMime = "image/png")
            val extractor = EpubMetadataExtractor(maxCoverBytes = 64)
            assertNull(extractor.validateAndExtract("big-cover.epub", bigCover).metadata.coverImage)
        }
    }

    @Test
    fun `rejects XXE and Billion Laughs DOCTYPE payloads in container xml and OPF`() {
        withTempDir { dir ->
            val extractor = EpubMetadataExtractor()

            // 1. XXE in META-INF/container.xml
            val xxeContainer = dir.resolve("xxe-container.epub")
            val maliciousContainer = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE container [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <container version="1.0">
                  <rootfiles><rootfile full-path="&xxe;"/></rootfiles>
                </container>
            """.trimIndent()
            createZip(
                xxeContainer,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to maliciousContainer.toByteArray(Charsets.UTF_8),
                ),
            )
            assertFailsWith<BookValidationException> {
                extractor.validateAndExtract("xxe-container.epub", xxeContainer)
            }

            // 2. XXE in OPF
            val xxeOpf = dir.resolve("xxe-opf.epub")
            val maliciousOpf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE package [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>&xxe;</dc:title>
                  </metadata>
                </package>
            """.trimIndent()
            createZip(
                xxeOpf,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                    "OEBPS/content.opf" to maliciousOpf.toByteArray(Charsets.UTF_8),
                ),
            )
            assertFailsWith<BookValidationException> {
                extractor.validateAndExtract("xxe-opf.epub", xxeOpf)
            }

            // 3. Billion Laughs entity expansion in OPF
            val laughsOpf = dir.resolve("laughs.epub")
            val entityBombOpf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE package [
                  <!ENTITY a "AAAAAAAAAA">
                  <!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
                ]>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>&b;</dc:title>
                  </metadata>
                </package>
            """.trimIndent()
            createZip(
                laughsOpf,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                    "OEBPS/content.opf" to entityBombOpf.toByteArray(Charsets.UTF_8),
                ),
            )
            assertFailsWith<BookValidationException> {
                extractor.validateAndExtract("laughs.epub", laughsOpf)
            }

            // 4. Encoded traversal in container.xml full-path
            val encodedOpfPath = dir.resolve("encoded-opf.epub")
            val encodedContainer = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0">
                  <rootfiles><rootfile full-path="%2e%2e/secret.opf"/></rootfiles>
                </container>
            """.trimIndent()
            createZip(
                encodedOpfPath,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to encodedContainer.toByteArray(Charsets.UTF_8),
                ),
            )
            assertFailsWith<BookValidationException> {
                extractor.validateAndExtract("encoded-opf.epub", encodedOpfPath)
            }
        }
    }

    @Test
    fun `blocks Zip Slip variants, Zip Bombs, duplicates, bad mimetype, and missing container`() {
        withTempDir { dir ->
            val validator = EpubValidator(
                maxFileBytes = 5 * 1024 * 1024,
                maxEntries = 10,
                maxUncompressedBytes = 1024 * 1024,
                maxCompressionRatio = 40.0,
                maxSingleEntryBytes = 512 * 1024,
            )

            // Backslash, absolute, drive letter, dot-dot
            val unsafePaths = listOf(
                "../evil.txt",
                "OEBPS/../../evil.txt",
                "OEBPS\\evil.xhtml",
                "/etc/passwd",
                "C:/Windows/win.ini",
                "foo:bar.txt",
                "bad\u0000name.txt",
            )
            for (badPath in unsafePaths) {
                assertTrue(EpubValidator.isUnsafeZipPath(badPath), "expected unsafe path: $badPath")
                val epub = dir.resolve("unsafe-${badPath.hashCode()}.epub")
                createZip(
                    epub,
                    listOf(
                        "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                        "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                        badPath to "x".toByteArray(),
                    ),
                )
                assertFailsWith<BookValidationException>("should reject $badPath") {
                    validator.validate("test.epub", epub)
                }
            }

            // Zip Bomb by compression ratio (400KB of zeros compresses to <1KB -> >400x)
            val ratioBomb = dir.resolve("ratio-bomb.epub")
            createZip(
                ratioBomb,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                    "OEBPS/zeros.bin" to ByteArray(400 * 1024),
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("ratio-bomb.epub", ratioBomb)
            }

            // Zip Bomb by single-entry size limit (uncompressed / STORED won't trip ratio, trips single entry!)
            val singleEntryEpub = dir.resolve("single-entry.epub")
            val randomBytes = ByteArray(600 * 1024) { (it * 31 + 7).toByte() }
            createZip(
                singleEntryEpub,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                    "OEBPS/data.bin" to randomBytes,
                ),
                compressionLevel = Deflater.NO_COMPRESSION,
            )
            assertFailsWith<BookValidationException> {
                validator.validate("single-entry.epub", singleEntryEpub)
            }

            // Max entries exceeded
            val manyEntries = dir.resolve("many.epub")
            val list = mutableListOf(
                "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
            )
            repeat(10) { list.add("OEBPS/p$it.xhtml" to "ok".toByteArray()) }
            createZip(manyEntries, list)
            assertFailsWith<BookValidationException> {
                validator.validate("many.epub", manyEntries)
            }

            // Duplicate normalized ZIP entry (parser differential defense)
            val dupEntry = dir.resolve("dup.epub")
            createZip(
                dupEntry,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                    "OEBPS/ch1.xhtml" to "first".toByteArray(),
                    "OEBPS/./ch1.xhtml" to "second".toByteArray(),
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("dup.epub", dupEntry)
            }

            // Missing mimetype
            val noMime = dir.resolve("nomime.epub")
            createZip(noMime, listOf("META-INF/container.xml" to defaultContainerXml.toByteArray()))
            assertFailsWith<BookValidationException> {
                validator.validate("nomime.epub", noMime)
            }

            // Wrong mimetype
            val badMime = dir.resolve("badmime.epub")
            createZip(
                badMime,
                listOf(
                    "mimetype" to "application/zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to defaultContainerXml.toByteArray(),
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("badmime.epub", badMime)
            }

            // Missing container.xml
            val noContainer = dir.resolve("nocontainer.epub")
            createZip(noContainer, listOf("mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII)))
            assertFailsWith<BookValidationException> {
                validator.validate("nocontainer.epub", noContainer)
            }

            // Corrupt ZIP bytes with valid magic prefix
            val corrupt = dir.resolve("corrupt.epub")
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            out.write("garbage-not-zip".toByteArray())
            Files.write(corrupt, out.toByteArray())
            assertFailsWith<BookValidationException> {
                validator.validate("corrupt.epub", corrupt)
            }
        }
    }

    @Test
    fun `rejects ZipInputStream vs ZipFile polyglot archives and forged central-directory sizes`() {
        withTempDir { dir ->
            val validator = EpubValidator(
                maxFileBytes = 5 * 1024 * 1024,
                maxEntries = 10,
                maxUncompressedBytes = 1024 * 1024,
                maxCompressionRatio = 40.0,
                maxSingleEntryBytes = 512 * 1024,
            )
            val extractor = EpubMetadataExtractor(validator = validator)

            val validEntries = listOf(
                "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                "OEBPS/ch1.xhtml" to "<html><body>Tiny chapter</body></html>".toByteArray(Charsets.UTF_8),
            )

            // 1. Extra benign entry present ONLY in central directory (concatenated ZIP polyglot)
            val extraCdEpub = dir.resolve("polyglot-extra-cd.epub")
            Files.write(
                extraCdEpub,
                buildConcatenatedPolyglotZip(
                    localEntries = validEntries,
                    centralEntries = validEntries + ("OEBPS/hidden.xhtml" to "<html>hidden</html>".toByteArray()),
                ),
            )
            // Sanity check the synthetic polyglot actually causes ZipInputStream vs ZipFile divergence
            assertEquals(3, countZipInputStreamEntries(extraCdEpub))
            assertEquals(4, countZipFileEntries(extraCdEpub))
            assertFailsWith<BookValidationException> {
                validator.validate("polyglot-extra-cd.epub", extraCdEpub)
            }
            assertFailsWith<BookValidationException> {
                extractor.validateAndExtract("polyglot-extra-cd.epub", extraCdEpub)
            }

            // 2. Identical entry names, hidden Zip Bomb ONLY in central directory
            val hiddenBombEpub = dir.resolve("polyglot-cd-bomb.epub")
            Files.write(
                hiddenBombEpub,
                buildConcatenatedPolyglotZip(
                    localEntries = validEntries,
                    centralEntries = listOf(
                        "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                        "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                        "OEBPS/ch1.xhtml" to ByteArray(400 * 1024),
                    ),
                ),
            )
            assertEquals(3, countZipInputStreamEntries(hiddenBombEpub))
            assertEquals(3, countZipFileEntries(hiddenBombEpub))
            assertFailsWith<BookValidationException> {
                validator.validate("polyglot-cd-bomb.epub", hiddenBombEpub)
            }
            assertFailsWith<BookValidationException> {
                extractor.validateAndExtract("polyglot-cd-bomb.epub", hiddenBombEpub)
            }

            // 3. Extra Zip Slip entry hidden in central directory
            val cdSlipEpub = dir.resolve("polyglot-cd-slip.epub")
            Files.write(
                cdSlipEpub,
                buildConcatenatedPolyglotZip(
                    localEntries = validEntries,
                    centralEntries = validEntries + ("../evil.txt" to "pwn".toByteArray()),
                ),
            )
            assertFailsWith<BookValidationException> {
                extractor.validateAndExtract("polyglot-cd-slip.epub", cdSlipEpub)
            }

            // 4. Entry present only in local headers (missing from central directory)
            val onlyLocalEpub = dir.resolve("polyglot-only-local.epub")
            Files.write(
                onlyLocalEpub,
                buildConcatenatedPolyglotZip(
                    localEntries = validEntries + ("OEBPS/only-local.xhtml" to "local".toByteArray()),
                    centralEntries = validEntries,
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("polyglot-only-local.epub", onlyLocalEpub)
            }

            // 5. Same normalized name set, mismatched raw entry name ('OEBPS/ch1.xhtml' vs 'OEBPS/./ch1.xhtml')
            val rawMismatchEpub = dir.resolve("polyglot-raw-mismatch.epub")
            Files.write(
                rawMismatchEpub,
                buildConcatenatedPolyglotZip(
                    localEntries = validEntries,
                    centralEntries = listOf(
                        "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                        "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                        "OEBPS/./ch1.xhtml" to "<html><body>Tiny chapter</body></html>".toByteArray(Charsets.UTF_8),
                    ),
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("polyglot-raw-mismatch.epub", rawMismatchEpub)
            }

            // 6. Same entry names, same total size cap, forged central-directory uncompressed size header (claims 10 bytes)
            val forgedSizeEpub = dir.resolve("forged-cd-size.epub")
            val oversizedStored = ByteArray(600 * 1024) { (it * 31 + 7).toByte() }
            createZip(
                forgedSizeEpub,
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                    "OEBPS/big.bin" to oversizedStored,
                ),
                compressionLevel = Deflater.NO_COMPRESSION,
            )
            val forgedBytes = forgeCentralDirectoryEntrySize(forgedSizeEpub, "OEBPS/big.bin", fakeUncompressedSize = 10)
            Files.write(forgedSizeEpub, forgedBytes)
            assertFailsWith<BookValidationException> {
                validator.validate("forged-cd-size.epub", forgedSizeEpub)
            }

            // 7. Identical entry names, mismatched decompressed size between LFH and CDH
            val sizeMismatchEpub = dir.resolve("polyglot-size-mismatch.epub")
            Files.write(
                sizeMismatchEpub,
                buildConcatenatedPolyglotZip(
                    localEntries = validEntries,
                    centralEntries = listOf(
                        "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                        "META-INF/container.xml" to defaultContainerXml.toByteArray(Charsets.UTF_8),
                        "OEBPS/ch1.xhtml" to "<html><body>Different length chapter content</body></html>".toByteArray(Charsets.UTF_8),
                    ),
                ),
            )
            assertFailsWith<BookValidationException> {
                validator.validate("polyglot-size-mismatch.epub", sizeMismatchEpub)
            }
        }
    }

    private fun countZipInputStreamEntries(zipPath: Path): Int {
        var count = 0
        ZipInputStream(Files.newInputStream(zipPath)).use { zis ->
            while (zis.nextEntry != null) {
                count++
                zis.closeEntry()
            }
        }
        return count
    }

    private fun countZipFileEntries(zipPath: Path): Int = ZipFile(zipPath.toFile()).use { zip ->
        var count = 0
        val e = zip.entries()
        while (e.hasMoreElements()) {
            e.nextElement()
            count++
        }
        count
    }

    private fun buildZipBytes(
        entries: List<Pair<String, ByteArray>>,
        compressionLevel: Int = Deflater.DEFAULT_COMPRESSION,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.setLevel(compressionLevel)
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /**
     * Concatenates two valid ZIPs (`localZip + shiftedCentralZip`) so that:
     * - Byte offset 0 begins with `localZip`'s `PK\x03\x04` headers (seen by `ZipInputStream`).
     * - The trailing EOCD points to `shiftedCentralZip`'s central directory (seen by `ZipFile` / `foliate-js`).
     */
    private fun buildConcatenatedPolyglotZip(
        localEntries: List<Pair<String, ByteArray>>,
        centralEntries: List<Pair<String, ByteArray>>,
    ): ByteArray {
        val zipA = buildZipBytes(localEntries)
        val zipB = buildZipBytes(centralEntries)
        val shift = zipA.size

        val patchedB = zipB.copyOf()
        val buf = ByteBuffer.wrap(patchedB).order(ByteOrder.LITTLE_ENDIAN)
        val eocdOffset = findEocdOffset(patchedB)
        val cdOffset = buf.getInt(eocdOffset + 16)
        val cdEntryCount = buf.getShort(eocdOffset + 10).toInt() and 0xFFFF

        // Shift every central-directory entry's relative local header offset by zipA.size
        var pos = cdOffset
        repeat(cdEntryCount) {
            check(buf.getInt(pos) == 0x02014B50) { "Invalid CDH signature at $pos" }
            val relOffset = buf.getInt(pos + 42)
            buf.putInt(pos + 42, relOffset + shift)
            val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
            pos += 46 + nameLen + extraLen + commentLen
        }
        // Shift EOCD central directory offset by zipA.size
        buf.putInt(eocdOffset + 16, cdOffset + shift)
        return zipA + patchedB
    }

    private fun forgeCentralDirectoryEntrySize(zipPath: Path, targetName: String, fakeUncompressedSize: Int): ByteArray {
        val data = Files.readAllBytes(zipPath)
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val eocdOffset = findEocdOffset(data)
        val cdOffset = buf.getInt(eocdOffset + 16)
        val cdEntryCount = buf.getShort(eocdOffset + 10).toInt() and 0xFFFF

        var pos = cdOffset
        var patched = false
        repeat(cdEntryCount) {
            check(buf.getInt(pos) == 0x02014B50) { "Invalid CDH signature at $pos" }
            val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
            val name = String(data, pos + 46, nameLen, Charsets.UTF_8)
            if (name == targetName) {
                buf.putInt(pos + 24, fakeUncompressedSize)
                patched = true
            }
            pos += 46 + nameLen + extraLen + commentLen
        }
        check(patched) { "Entry $targetName not found in central directory" }
        return data
    }

    private fun findEocdOffset(data: ByteArray): Int {
        for (i in data.size - 22 downTo 0) {
            if (data[i] == 0x50.toByte() &&
                data[i + 1] == 0x4B.toByte() &&
                data[i + 2] == 0x05.toByte() &&
                data[i + 3] == 0x06.toByte()
            ) {
                return i
            }
        }
        error("EOCD not found")
    }
}
