package com.onlinereader.localbook

import kotlinx.serialization.Serializable
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.EntityResolver
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

class EpubCoverImage(
    val entryPath: String,
    val mediaType: String,
    val extension: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EpubCoverImage) return false
        return entryPath == other.entryPath &&
            mediaType == other.mediaType &&
            extension == other.extension &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = entryPath.hashCode()
        result = 31 * result + mediaType.hashCode()
        result = 31 * result + extension.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }

    override fun toString(): String =
        "EpubCoverImage(entryPath=$entryPath, mediaType=$mediaType, extension=$extension, size=${bytes.size})"
}

@Serializable
data class EpubTocItem(
    val title: String,
    val href: String,
    val level: Int = 0,
    val children: List<EpubTocItem> = emptyList(),
)

data class EpubMetadata(
    val epubVersion: String?,
    val title: String?,
    val authors: List<String>,
    val language: String?,
    val description: String?,
    val identifier: String?,
    val opfPath: String,
    val spineCount: Int,
    val toc: List<EpubTocItem>,
    val coverImage: EpubCoverImage?,
) {
    val primaryAuthor: String? get() = authors.firstOrNull()
    val tocCount: Int get() = toc.sumOf(::countTocNodes)
    val chapterCount: Int get() = if (tocCount > 0) tocCount else spineCount

    fun flattenToc(): List<EpubTocItem> {
        val result = mutableListOf<EpubTocItem>()
        fun walk(items: List<EpubTocItem>) {
            for (item in items) {
                result.add(item.copy(children = emptyList()))
                if (item.children.isNotEmpty()) walk(item.children)
            }
        }
        walk(toc)
        return result
    }

    private fun countTocNodes(item: EpubTocItem): Int = 1 + item.children.sumOf(::countTocNodes)
}

data class EpubInspectionResult(
    val validation: EpubValidationResult,
    val metadata: EpubMetadata,
)

/**
 * XXE-hardened EPUB metadata, cover image, and TOC extractor.
 *
 * Security invariants:
 * - Never extracts archive contents to disk.
 * - Re-checks central-directory entry paths for Zip Slip, duplicates, and entry count caps
 *   to defend against local-header vs central-directory polyglot ZIPs.
 * - Parses all XML documents with DOCTYPE, DTDs, XInclude, and external entities disabled.
 * - Validates cover image MIME type, raster magic bytes (rejects SVG/HTML), and byte-size cap.
 * - Bounds XML entry sizes, TOC node counts, TOC nesting depth, and title lengths.
 */
class EpubMetadataExtractor(
    private val validator: EpubValidator = EpubValidator(),
    private val maxXmlEntryBytes: Long = 2L * 1024 * 1024,
    private val maxCoverBytes: Long = 5L * 1024 * 1024,
    private val maxEntries: Int = 4_096,
    private val maxTocEntries: Int = 2_000,
    private val maxTocDepth: Int = 8,
    private val maxTocTitleLength: Int = 120,
) {
    init {
        require(maxXmlEntryBytes > 0L) { "maxXmlEntryBytes must be positive" }
        require(maxCoverBytes > 0L) { "maxCoverBytes must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxTocEntries > 0) { "maxTocEntries must be positive" }
        require(maxTocDepth > 0) { "maxTocDepth must be positive" }
    }

    /**
     * Validates an EPUB upload with [validator] and extracts metadata, cover image, and TOC hint.
     */
    fun validateAndExtract(originalFilename: String, file: Path): EpubInspectionResult {
        val validation = validator.validate(originalFilename, file)
        val metadata = extractMetadata(file)
        return EpubInspectionResult(validation = validation, metadata = metadata)
    }

    /**
     * Extracts metadata, cover image, and TOC hint from an EPUB archive without writing anything to disk.
     * Throws [BookValidationException] if central directory entries are unsafe, required XML files are
     * missing, or `container.xml`/OPF contain invalid XML or disallowed `DOCTYPE`/XXE payloads.
     */
    fun extractMetadata(file: Path): EpubMetadata {
        val zipFile = try {
            ZipFile(file.toFile(), StandardCharsets.UTF_8)
        } catch (e: ZipException) {
            throw BookValidationException("Invalid or corrupted EPUB ZIP archive", e)
        } catch (e: Exception) {
            throw BookValidationException("Failed to open EPUB archive", e)
        }

        zipFile.use { zip ->
            val entriesByPath = indexAndVerifyCentralDirectory(zip)

            val containerEntry = entriesByPath[EpubValidator.CONTAINER_XML_PATH]
                ?: throw BookValidationException("Missing required META-INF/container.xml entry")
            val containerBytes = readEntryBytesLimited(zip, containerEntry, maxXmlEntryBytes, "META-INF/container.xml")
            val containerDoc = parseXmlStrict(containerBytes, "META-INF/container.xml")
            val rawOpfPath = extractOpfPath(containerDoc)
            val opfPath = resolveArchiveRelativePath("", rawOpfPath)
                ?: throw BookValidationException("Unsafe or invalid OPF rootfile path: $rawOpfPath")

            val opfEntry = entriesByPath[opfPath]
                ?: throw BookValidationException("Referenced OPF package document not found: $opfPath")
            val opfBytes = readEntryBytesLimited(zip, opfEntry, maxXmlEntryBytes, opfPath)
            val opfDoc = parseXmlStrict(opfBytes, opfPath)

            val packageEl = opfDoc.documentElement
                ?: throw BookValidationException("OPF document has no root element")
            if (localNameOf(packageEl) != "package") {
                throw BookValidationException("OPF root element must be <package>")
            }

            val epubVersion = packageEl.getAttribute("version").trim().ifBlank { null }
            val uniqueIdentifierId = packageEl.getAttribute("unique-identifier").trim().ifBlank { null }
            val opfDir = parentDir(opfPath)

            val metadataEl = firstChildByLocalName(packageEl, "metadata")
            val manifestEl = firstChildByLocalName(packageEl, "manifest")
            val spineEl = firstChildByLocalName(packageEl, "spine")

            val title = metadataEl?.let { firstChildText(it, "title") }?.let { cleanMetaText(it, 200) }
            val authors = metadataEl?.let { allChildTexts(it, "creator") }
                ?.mapNotNull { cleanMetaText(it, 100) }
                ?.distinct()
                ?: emptyList()
            val language = metadataEl?.let { firstChildText(it, "language") }?.let { cleanMetaText(it, 40) }
            val description = metadataEl?.let { firstChildText(it, "description") }
                ?.let(::stripHtmlAndNormalize)
                ?.let { cleanMetaText(it, 4_000) }
            val identifier = metadataEl?.let { extractIdentifier(it, uniqueIdentifierId) }?.let { cleanMetaText(it, 200) }
            val epub2CoverId = metadataEl?.let(::extractEpub2CoverId)

            val manifest = manifestEl?.let { parseManifest(it, opfDir) } ?: emptyMap()
            val spineCount = spineEl?.let { countValidSpineItems(it, manifest) } ?: 0
            val spineTocId = spineEl?.getAttribute("toc")?.trim()?.ifBlank { null }

            val coverImage = extractCoverImage(zip, entriesByPath, manifest, epub2CoverId)
            val toc = extractTocBestEffort(zip, entriesByPath, manifest, spineTocId)

            return EpubMetadata(
                epubVersion = epubVersion,
                title = title,
                authors = authors,
                language = language,
                description = description,
                identifier = identifier,
                opfPath = opfPath,
                spineCount = spineCount,
                toc = toc,
                coverImage = coverImage,
            )
        }
    }

    private fun indexAndVerifyCentralDirectory(zip: ZipFile): Map<String, ZipEntry> {
        val entries = HashMap<String, ZipEntry>()
        var count = 0
        val enumeration = zip.entries()
        while (enumeration.hasMoreElements()) {
            val entry = enumeration.nextElement()
            count++
            if (count > maxEntries) {
                throw BookValidationException("EPUB central directory exceeds maximum entry count ($maxEntries)")
            }
            val name = entry.name
            if (EpubValidator.isUnsafeZipPath(name)) {
                throw BookValidationException("Blocked unsafe ZIP central-directory entry: $name")
            }
            val normalized = EpubValidator.normalizeZipEntryPath(name)
            if (entries.putIfAbsent(normalized, entry) != null) {
                throw BookValidationException("Duplicate ZIP central-directory entry: $name")
            }
        }
        return entries
    }

    private fun extractOpfPath(containerDoc: Document): String {
        val root = containerDoc.documentElement
            ?: throw BookValidationException("container.xml has no root element")
        val rootfiles = childElementsByLocalName(root, "rootfiles")
        var fallback: String? = null
        for (rfContainer in rootfiles) {
            for (rf in childElementsByLocalName(rfContainer, "rootfile")) {
                val fullPath = rf.getAttribute("full-path").trim()
                if (fullPath.isEmpty()) continue
                val mediaType = rf.getAttribute("media-type").trim()
                if (mediaType.equals("application/oebps-package+xml", ignoreCase = true)) {
                    return fullPath
                }
                if (fallback == null) {
                    fallback = fullPath
                }
            }
        }
        return fallback ?: throw BookValidationException("container.xml does not specify an OPF rootfile")
    }

    private data class ManifestItem(
        val id: String,
        val resolvedPath: String,
        val mediaType: String,
        val properties: Set<String>,
    )

    private fun parseManifest(manifestEl: Element, opfDir: String): Map<String, ManifestItem> {
        val map = LinkedHashMap<String, ManifestItem>()
        for (item in childElementsByLocalName(manifestEl, "item")) {
            val id = item.getAttribute("id").trim()
            val href = item.getAttribute("href").trim()
            if (id.isEmpty() || href.isEmpty()) continue
            val resolved = resolveArchiveRelativePath(opfDir, href) ?: continue
            val mediaType = item.getAttribute("media-type").trim().lowercase()
            val props = item.getAttribute("properties").trim()
                .split(whitespaceRegex)
                .filter { it.isNotEmpty() }
                .map { it.lowercase() }
                .toSet()
            map[id] = ManifestItem(
                id = id,
                resolvedPath = resolved,
                mediaType = mediaType,
                properties = props,
            )
        }
        return map
    }

    private fun countValidSpineItems(spineEl: Element, manifest: Map<String, ManifestItem>): Int {
        var count = 0
        for (itemref in childElementsByLocalName(spineEl, "itemref")) {
            val idref = itemref.getAttribute("idref").trim()
            if (idref.isNotEmpty() && manifest.containsKey(idref)) {
                count++
            }
        }
        return count
    }

    private fun extractIdentifier(metadataEl: Element, uniqueIdentifierId: String?): String? {
        var firstNonBlank: String? = null
        for (child in childElementsByLocalName(metadataEl, "identifier")) {
            val text = child.textContent?.trim().orEmpty()
            if (text.isEmpty()) continue
            if (firstNonBlank == null) firstNonBlank = text
            if (uniqueIdentifierId != null && child.getAttribute("id").trim() == uniqueIdentifierId) {
                return text
            }
        }
        return firstNonBlank
    }

    private fun extractEpub2CoverId(metadataEl: Element): String? {
        for (meta in childElementsByLocalName(metadataEl, "meta")) {
            if (meta.getAttribute("name").trim().equals("cover", ignoreCase = true)) {
                val content = meta.getAttribute("content").trim()
                if (content.isNotEmpty()) return content
            }
        }
        return null
    }

    private fun extractCoverImage(
        zip: ZipFile,
        entriesByPath: Map<String, ZipEntry>,
        manifest: Map<String, ManifestItem>,
        epub2CoverId: String?,
    ): EpubCoverImage? {
        val candidates = mutableListOf<ManifestItem>()
        // 1. EPUB 3 cover-image property
        manifest.values.firstOrNull { "cover-image" in it.properties }?.let(candidates::add)
        // 2. EPUB 2 <meta name="cover" content="id">
        epub2CoverId?.let { manifest[it] }?.let { if (it !in candidates) candidates.add(it) }
        // 3. Conservative manifest id fallback
        manifest.values.firstOrNull {
            it.id.equals("cover-image", ignoreCase = true) || it.id.equals("cover", ignoreCase = true)
        }?.let { if (it !in candidates) candidates.add(it) }

        for (item in candidates) {
            val canonicalMime = normalizeAllowedImageMime(item.mediaType) ?: continue
            val entry = entriesByPath[item.resolvedPath] ?: continue
            if (entry.isDirectory) continue

            val bytes = try {
                readEntryBytesLimited(zip, entry, maxCoverBytes, item.resolvedPath)
            } catch (_: BookValidationException) {
                continue
            }
            if (bytes.isEmpty()) continue

            val detectedExt = detectRasterImageExtension(bytes) ?: continue
            val expectedExt = mimeToExtension[canonicalMime]
            if (expectedExt != null && expectedExt != detectedExt) {
                // Skip spoofed image whose magic bytes do not match declared MIME type
                continue
            }
            return EpubCoverImage(
                entryPath = item.resolvedPath,
                mediaType = extensionToMime[detectedExt] ?: canonicalMime,
                extension = detectedExt,
                bytes = bytes,
            )
        }
        return null
    }

    private fun extractTocBestEffort(
        zip: ZipFile,
        entriesByPath: Map<String, ZipEntry>,
        manifest: Map<String, ManifestItem>,
        spineTocId: String?,
    ): List<EpubTocItem> {
        // 1. Prefer EPUB 3 nav document
        val navItem = manifest.values.firstOrNull { "nav" in it.properties }
        if (navItem != null) {
            val navEntry = entriesByPath[navItem.resolvedPath]
            if (navEntry != null && !navEntry.isDirectory) {
                val navToc = runCatching {
                    val bytes = readEntryBytesLimited(zip, navEntry, maxXmlEntryBytes, navItem.resolvedPath)
                    val doc = parseXmlStrict(bytes, navItem.resolvedPath)
                    parseEpub3NavToc(doc, parentDir(navItem.resolvedPath))
                }.getOrNull()
                if (!navToc.isNullOrEmpty()) return navToc
            }
        }

        // 2. Fallback to EPUB 2 NCX document
        val ncxItem = spineTocId?.let { manifest[it] }
            ?: manifest.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }
        if (ncxItem != null) {
            val ncxEntry = entriesByPath[ncxItem.resolvedPath]
            if (ncxEntry != null && !ncxEntry.isDirectory) {
                val ncxToc = runCatching {
                    val bytes = readEntryBytesLimited(zip, ncxEntry, maxXmlEntryBytes, ncxItem.resolvedPath)
                    val doc = parseXmlStrict(bytes, ncxItem.resolvedPath)
                    parseEpub2NcxToc(doc, parentDir(ncxItem.resolvedPath))
                }.getOrNull()
                if (!ncxToc.isNullOrEmpty()) return ncxToc
            }
        }

        return emptyList()
    }

    private fun parseEpub3NavToc(doc: Document, navDir: String): List<EpubTocItem> {
        val navElements = collectElementsByLocalName(doc.documentElement, "nav")
        val tocNav = navElements.firstOrNull(::isTocNavElement)
            ?: navElements.firstOrNull { firstChildByLocalName(it, "ol") != null }
            ?: return emptyList()
        val rootOl = firstChildByLocalName(tocNav, "ol") ?: return emptyList()
        val counter = intArrayOf(0)
        return parseNavOl(rootOl, navDir, level = 0, counter = counter)
    }

    private fun isTocNavElement(nav: Element): Boolean {
        val epubType = nav.getAttributeNS(EPUB_OPS_NS, "type").trim()
        if (epubType.split(whitespaceRegex).any { it.equals("toc", ignoreCase = true) }) {
            return true
        }
        val rawType = nav.getAttribute("epub:type").trim()
        if (rawType.split(whitespaceRegex).any { it.equals("toc", ignoreCase = true) }) {
            return true
        }
        val role = nav.getAttribute("role").trim()
        if (role.equals("doc-toc", ignoreCase = true)) {
            return true
        }
        val plainType = nav.getAttribute("type").trim()
        return plainType.equals("toc", ignoreCase = true)
    }

    private fun parseNavOl(ol: Element, navDir: String, level: Int, counter: IntArray): List<EpubTocItem> {
        if (level >= maxTocDepth || counter[0] >= maxTocEntries) return emptyList()
        val items = mutableListOf<EpubTocItem>()
        for (li in childElementsByLocalName(ol, "li")) {
            if (counter[0] >= maxTocEntries) break
            val link = firstChildByLocalName(li, "a")
            val labelEl = link ?: firstChildByLocalName(li, "span")
            val title = cleanMetaText(labelEl?.textContent.orEmpty(), maxTocTitleLength) ?: continue
            val rawHref = link?.getAttribute("href")?.trim().orEmpty()
            val safeHref = if (rawHref.isNotEmpty()) sanitizeTocHref(navDir, rawHref) else ""

            counter[0]++
            val nestedOl = firstChildByLocalName(li, "ol")
            val children = if (nestedOl != null && level + 1 < maxTocDepth) {
                parseNavOl(nestedOl, navDir, level + 1, counter)
            } else {
                emptyList()
            }
            items.add(EpubTocItem(title = title, href = safeHref, level = level, children = children))
        }
        return items
    }

    private fun parseEpub2NcxToc(doc: Document, ncxDir: String): List<EpubTocItem> {
        val root = doc.documentElement ?: return emptyList()
        val navMap = firstChildByLocalName(root, "navMap") ?: return emptyList()
        val counter = intArrayOf(0)
        return parseNcxNavPoints(navMap, ncxDir, level = 0, counter = counter)
    }

    private fun parseNcxNavPoints(parent: Element, ncxDir: String, level: Int, counter: IntArray): List<EpubTocItem> {
        if (level >= maxTocDepth || counter[0] >= maxTocEntries) return emptyList()
        val items = mutableListOf<EpubTocItem>()
        for (np in childElementsByLocalName(parent, "navPoint")) {
            if (counter[0] >= maxTocEntries) break
            val navLabel = firstChildByLocalName(np, "navLabel")
            val labelText = navLabel?.let { firstChildText(it, "text") }.orEmpty()
            val title = cleanMetaText(labelText, maxTocTitleLength) ?: continue
            val contentEl = firstChildByLocalName(np, "content")
            val rawSrc = contentEl?.getAttribute("src")?.trim().orEmpty()
            val safeHref = if (rawSrc.isNotEmpty()) sanitizeTocHref(ncxDir, rawSrc) else ""

            counter[0]++
            val children = if (level + 1 < maxTocDepth) {
                parseNcxNavPoints(np, ncxDir, level + 1, counter)
            } else {
                emptyList()
            }
            items.add(EpubTocItem(title = title, href = safeHref, level = level, children = children))
        }
        return items
    }

    private fun sanitizeTocHref(baseDir: String, rawHref: String): String {
        val lower = rawHref.lowercase()
        if (lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("data:") ||
            lower.startsWith("file:")
        ) {
            return ""
        }
        val hashIndex = rawHref.indexOf('#')
        val pathPart = if (hashIndex >= 0) rawHref.substring(0, hashIndex) else rawHref
        val fragment = if (hashIndex >= 0) rawHref.substring(hashIndex) else ""
        if (pathPart.isEmpty()) return fragment.take(128)
        val resolved = resolveArchiveRelativePath(baseDir, pathPart) ?: return ""
        return (resolved + fragment).take(512)
    }

    private fun readEntryBytesLimited(
        zip: ZipFile,
        entry: ZipEntry,
        maxBytes: Long,
        label: String,
    ): ByteArray {
        if (entry.isDirectory) {
            throw BookValidationException("Expected file entry but found directory: $label")
        }
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0L
        zip.getInputStream(entry).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw BookValidationException("EPUB entry '$label' exceeds size limit ($maxBytes bytes)")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    companion object {
        private const val EPUB_OPS_NS = "http://www.idpf.org/2007/ops"
        private val whitespaceRegex = Regex("""\s+""")
        private val simpleTagRegex = Regex("""<[^>]{0,200}>""")

        private val mimeToExtension = mapOf(
            "image/jpeg" to "jpg",
            "image/png" to "png",
            "image/webp" to "webp",
            "image/gif" to "gif",
            "image/avif" to "avif",
        )
        private val extensionToMime = mapOf(
            "jpg" to "image/jpeg",
            "png" to "image/png",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "avif" to "image/avif",
        )

        /**
         * Parses XML with full XXE/DTD/DOCTYPE hardening.
         * Any `<!DOCTYPE>`, external entity, or malformed XML throws [BookValidationException].
         */
        internal fun parseXmlStrict(bytes: ByteArray, sourceLabel: String): Document {
            val factory = createSecureDocumentBuilderFactory()
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver(
                EntityResolver { _, _ ->
                    throw SAXException("External entities are forbidden in EPUB XML")
                },
            )
            builder.setErrorHandler(
                object : ErrorHandler {
                    override fun warning(exception: SAXParseException) {}
                    override fun error(exception: SAXParseException) {
                        throw exception
                    }

                    override fun fatalError(exception: SAXParseException) {
                        throw exception
                    }
                },
            )
            return try {
                builder.parse(InputSource(ByteArrayInputStream(bytes)))
            } catch (e: Exception) {
                throw BookValidationException("Rejected unsafe or invalid XML in $sourceLabel", e)
            }
        }

        private fun createSecureDocumentBuilderFactory(): DocumentBuilderFactory {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = true
            factory.isValidating = false
            factory.isExpandEntityReferences = false
            factory.isXIncludeAware = false
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            try {
                factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            } catch (_: Exception) {
                // Ignore if underlying XML parser does not support optional feature
            }
            try {
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            } catch (_: Exception) {
                // Ignore if underlying XML parser does not support optional attribute
            }
            try {
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            } catch (_: Exception) {
                // Ignore if underlying XML parser does not support optional attribute
            }
            return factory
        }

        /**
         * Resolves a relative archive href against [baseDir], percent-decoding safely and rejecting
         * any traversal escaping archive root, backslashes, drive letters, or control chars.
         */
        internal fun resolveArchiveRelativePath(baseDir: String, rawHref: String): String? {
            val withoutQueryOrFragment = rawHref.substringBefore('#').substringBefore('?')
            if (withoutQueryOrFragment.isBlank()) return null
            val decoded = try {
                URLDecoder.decode(withoutQueryOrFragment.replace("+", "%2B"), StandardCharsets.UTF_8)
            } catch (_: Exception) {
                return null
            }
            if (decoded.any { it.code < 0x20 || it.code == 0x7F }) return null
            if (decoded.contains('\\') || decoded.contains(':') || decoded.startsWith('/')) return null

            val stack = ArrayDeque<String>()
            if (baseDir.isNotEmpty()) {
                for (seg in baseDir.split('/')) {
                    if (seg.isNotEmpty() && seg != ".") stack.addLast(seg)
                }
            }
            for (seg in decoded.split('/')) {
                when (seg) {
                    "", "." -> continue
                    ".." -> {
                        if (stack.isEmpty()) return null // attempts to escape archive root
                        stack.removeLast()
                    }
                    else -> stack.addLast(seg)
                }
            }
            if (stack.isEmpty()) return null
            val resolved = stack.joinToString("/")
            return if (EpubValidator.isUnsafeZipPath(resolved)) null else resolved
        }

        private fun parentDir(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx < 0) "" else path.substring(0, idx)
        }

        private fun normalizeAllowedImageMime(rawMime: String): String? {
            return when (rawMime.substringBefore(';').trim().lowercase()) {
                "image/jpeg", "image/jpg" -> "image/jpeg"
                "image/png" -> "image/png"
                "image/webp" -> "image/webp"
                "image/gif" -> "image/gif"
                "image/avif" -> "image/avif"
                else -> null // intentionally rejects image/svg+xml and non-raster types
            }
        }

        /**
         * Verifies actual raster image magic bytes to prevent disguised HTML/SVG payloads.
         */
        internal fun detectRasterImageExtension(bytes: ByteArray): String? {
            if (bytes.size >= 3 &&
                bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte()
            ) {
                return "jpg"
            }
            if (bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte() &&
                bytes[4] == 0x0D.toByte() &&
                bytes[5] == 0x0A.toByte() &&
                bytes[6] == 0x1A.toByte() &&
                bytes[7] == 0x0A.toByte()
            ) {
                return "png"
            }
            if (bytes.size >= 6 &&
                bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == '8'.code.toByte() &&
                (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
                bytes[5] == 'a'.code.toByte()
            ) {
                return "gif"
            }
            if (bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            ) {
                return "webp"
            }
            if (bytes.size >= 12 &&
                bytes[4] == 'f'.code.toByte() &&
                bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() &&
                bytes[7] == 'p'.code.toByte()
            ) {
                val brand = String(bytes, 8, 4, Charsets.US_ASCII)
                if (brand == "avif" || brand == "avis" || brand == "mif1") {
                    return "avif"
                }
            }
            return null
        }

        private fun localNameOf(el: Element): String = el.localName ?: el.tagName.substringAfter(':')

        private fun firstChildByLocalName(parent: Element, localName: String): Element? {
            var node: Node? = parent.firstChild
            while (node != null) {
                if (node is Element && localNameOf(node) == localName) {
                    return node
                }
                node = node.nextSibling
            }
            return null
        }

        private fun childElementsByLocalName(parent: Element, localName: String): List<Element> {
            val result = mutableListOf<Element>()
            var node: Node? = parent.firstChild
            while (node != null) {
                if (node is Element && localNameOf(node) == localName) {
                    result.add(node)
                }
                node = node.nextSibling
            }
            return result
        }

        private fun collectElementsByLocalName(root: Element?, localName: String): List<Element> {
            if (root == null) return emptyList()
            val result = mutableListOf<Element>()
            fun walk(el: Element) {
                if (localNameOf(el) == localName) result.add(el)
                var node: Node? = el.firstChild
                while (node != null) {
                    if (node is Element) walk(node)
                    node = node.nextSibling
                }
            }
            walk(root)
            return result
        }

        private fun firstChildText(parent: Element, localName: String): String? =
            firstChildByLocalName(parent, localName)?.textContent?.trim()?.ifBlank { null }

        private fun allChildTexts(parent: Element, localName: String): List<String> =
            childElementsByLocalName(parent, localName).mapNotNull { it.textContent?.trim()?.ifBlank { null } }

        private fun stripHtmlAndNormalize(raw: String): String =
            simpleTagRegex.replace(raw, " ")

        private fun cleanMetaText(raw: String, maxLength: Int): String? {
            val sb = StringBuilder(minOf(raw.length, maxLength * 2))
            for (ch in raw) {
                if (ch.code < 0x20 || ch.code == 0x7F) sb.append(' ') else sb.append(ch)
            }
            val normalized = whitespaceRegex.replace(sb.toString(), " ").trim()
            if (normalized.isEmpty()) return null
            if (normalized.length <= maxLength) return normalized
            return if (maxLength <= 1) normalized.take(maxLength) else normalized.take(maxLength - 1).trimEnd() + "…"
        }
    }
}
