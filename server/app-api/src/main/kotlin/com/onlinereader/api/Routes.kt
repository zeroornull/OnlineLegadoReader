package com.onlinereader.api

import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.BookshelfItemsTable
import com.onlinereader.db.DatabaseHandle
import com.onlinereader.db.UsersTable
import com.onlinereader.localbook.BookValidationException
import com.onlinereader.localbook.EpubValidator
import com.onlinereader.localbook.LocalBookStorage
import com.onlinereader.localbook.TxtChapterSplitter
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.staticFiles
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.jvm.javaio.copyTo
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.file.Files
import java.security.MessageDigest

fun Route.registerApiRoutes(
    config: AppConfig,
    dbHandle: DatabaseHandle,
    authService: AuthService,
    bookStorage: LocalBookStorage,
    epubValidator: EpubValidator,
) {
    val db = dbHandle.database

    fun ApplicationCall.requireAuth(): AuthPrincipal {
        val header = request.headers[HttpHeaders.Authorization].orEmpty()
        val token = header.removePrefix("Bearer ").trim()
        if (token.isEmpty()) throw AuthException(401, "Missing Bearer token")
        return authService.verifyToken(token) ?: throw AuthException(401, "Invalid or expired token")
    }

    route("/api") {
        get("/health") {
            call.respond(
                HealthResponse(
                    status = "ok",
                    version = "0.1.0-SNAPSHOT",
                    dbType = dbHandle.dbType.name,
                    timestamp = System.currentTimeMillis(),
                ),
            )
        }

        route("/auth") {
            post("/register") {
                val req = call.receive<RegisterRequest>()
                call.respond(HttpStatusCode.Created, authService.register(req))
            }

            post("/login") {
                val req = call.receive<LoginRequest>()
                call.respond(authService.login(req))
            }

            get("/me") {
                val principal = call.requireAuth()
                val user = transaction(db) {
                    UsersTable.selectAll()
                        .where { UsersTable.id eq principal.userId }
                        .firstOrNull()
                } ?: throw AuthException(401, "User not found")
                call.respond(
                    UserProfile(
                        id = user[UsersTable.id],
                        username = user[UsersTable.username],
                        role = user[UsersTable.role],
                        quotaBytes = user[UsersTable.quotaBytes],
                    ),
                )
            }
        }

        route("/admin") {
            get("/invites") {
                val principal = call.requireAuth()
                call.respond(authService.listInviteCodes(principal))
            }

            post("/invites") {
                val principal = call.requireAuth()
                val req = call.receive<CreateInviteRequest>()
                call.respond(HttpStatusCode.Created, authService.createInviteCode(principal, req))
            }
        }

        route("/sources") {
            // Lists PUBLIC pool + caller's own PRIVATE sources
            get {
                val principal = call.requireAuth()
                val sources = transaction(db) {
                    BookSourcesTable.selectAll()
                        .where {
                            (BookSourcesTable.scope eq "PUBLIC") or
                                ((BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId))
                        }
                        .map { row ->
                            BookSourceDto(
                                id = row[BookSourcesTable.id],
                                scope = row[BookSourcesTable.scope],
                                ownerId = row[BookSourcesTable.ownerId],
                                sourceUrl = row[BookSourcesTable.sourceUrl],
                                name = row[BookSourcesTable.name],
                                groupName = row[BookSourcesTable.groupName],
                                enabled = row[BookSourcesTable.enabled],
                                healthScore = row[BookSourcesTable.healthScore],
                                avgLatencyMs = row[BookSourcesTable.avgLatencyMs],
                                failStreak = row[BookSourcesTable.failStreak],
                                updatedAt = row[BookSourcesTable.updatedAt],
                            )
                        }
                }
                call.respond(sources)
            }

            post {
                val principal = call.requireAuth()
                val req = call.receive<CreateSourceRequest>()
                val scope = req.scope.uppercase()
                if (scope !in setOf("PUBLIC", "PRIVATE")) {
                    throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
                }
                if (scope == "PUBLIC" && !principal.isAdmin) {
                    throw AuthException(403, "Only admins can manage PUBLIC book sources")
                }
                if (req.name.isBlank() || req.sourceUrl.isBlank()) {
                    throw AuthException(400, "Source name and sourceUrl are required")
                }

                val now = System.currentTimeMillis()
                val hash = sha256Hex(req.rawJson)
                val ownerId = if (scope == "PUBLIC") null else principal.userId

                val id = transaction(db) {
                    BookSourcesTable.insert {
                        it[BookSourcesTable.scope] = scope
                        it[BookSourcesTable.ownerId] = ownerId
                        it[BookSourcesTable.sourceUrl] = req.sourceUrl.trim()
                        it[BookSourcesTable.name] = req.name.trim()
                        it[BookSourcesTable.groupName] = req.groupName?.trim()
                        it[BookSourcesTable.rawJson] = req.rawJson
                        it[BookSourcesTable.sourceHash] = hash
                        it[BookSourcesTable.enabled] = req.enabled
                        it[BookSourcesTable.updatedAt] = now
                    }[BookSourcesTable.id]
                }

                call.respond(
                    HttpStatusCode.Created,
                    BookSourceDto(
                        id = id,
                        scope = scope,
                        ownerId = ownerId,
                        sourceUrl = req.sourceUrl.trim(),
                        name = req.name.trim(),
                        groupName = req.groupName?.trim(),
                        enabled = req.enabled,
                        healthScore = 100.0,
                        avgLatencyMs = 0,
                        failStreak = 0,
                        updatedAt = now,
                    ),
                )
            }

            delete("/{id}") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")

                val deleted = transaction(db) {
                    val row = BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq id }
                        .firstOrNull() ?: return@transaction -1
                    val scope = row[BookSourcesTable.scope]
                    val ownerId = row[BookSourcesTable.ownerId]
                    if (scope == "PUBLIC" && !principal.isAdmin) {
                        throw AuthException(403, "Admin role required to delete PUBLIC sources")
                    }
                    if (scope == "PRIVATE" && ownerId != principal.userId) {
                        throw AuthException(403, "Cannot delete another user's PRIVATE source")
                    }
                    BookSourcesTable.deleteWhere { BookSourcesTable.id eq id }
                }

                if (deleted <= 0) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Source not found"))
                } else {
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        // SSE streaming search contract (ready for Legado rule execution fan-out)
        sse("/search/stream") {
            val header = call.request.headers[HttpHeaders.Authorization].orEmpty()
            val token = header.removePrefix("Bearer ").trim()
                .ifEmpty { call.request.queryParameters["token"].orEmpty() }
            val principal = authService.verifyToken(token)
            if (principal == null) {
                send(ServerSentEvent(event = "error", data = """{"error":"Unauthorized"}"""))
                return@sse
            }

            val query = call.request.queryParameters["q"]?.trim().orEmpty()
            if (query.isBlank()) {
                send(ServerSentEvent(event = "error", data = """{"error":"Missing query parameter q"}"""))
                return@sse
            }

            val enabledSources = transaction(db) {
                BookSourcesTable.selectAll()
                    .where {
                        (BookSourcesTable.enabled eq true) and (
                            (BookSourcesTable.scope eq "PUBLIC") or
                                ((BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId))
                            )
                    }
                    .count()
            }

            send(
                ServerSentEvent(
                    event = "status",
                    data = """{"query":${escapeJson(query)},"activeSources":$enabledSources,"message":"Search stream ready"}""",
                ),
            )
            send(
                ServerSentEvent(
                    event = "done",
                    data = """{"query":${escapeJson(query)},"resultCount":0}""",
                ),
            )
        }

        route("/bookshelf") {
            get {
                val principal = call.requireAuth()
                val items = transaction(db) {
                    (BookshelfItemsTable innerJoin BooksTable)
                        .selectAll()
                        .where { BookshelfItemsTable.userId eq principal.userId }
                        .map { row ->
                            BookshelfItemDto(
                                bookId = row[BooksTable.id],
                                name = row[BooksTable.name],
                                author = row[BooksTable.author],
                                type = row[BooksTable.type],
                                groupName = row[BookshelfItemsTable.groupName],
                                progressChapterIdx = row[BookshelfItemsTable.progressChapterIdx],
                                progressCfi = row[BookshelfItemsTable.progressCfi],
                                progressPct = row[BookshelfItemsTable.progressPct],
                                progressTextPos = row[BookshelfItemsTable.progressTextPos],
                                lastReadAt = row[BookshelfItemsTable.lastReadAt],
                                hasUpdate = row[BookshelfItemsTable.hasUpdate],
                            )
                        }
                }
                call.respond(items)
            }

            post("/progress") {
                val principal = call.requireAuth()
                val req = call.receive<UpdateProgressRequest>()
                val now = System.currentTimeMillis()
                transaction(db) {
                    val bookExists = BooksTable.selectAll()
                        .where { BooksTable.id eq req.bookId }
                        .firstOrNull()
                        ?: throw AuthException(404, "Book not found")
                    val bookOwner = bookExists[BooksTable.ownerId]
                    if (bookOwner != null && bookOwner != principal.userId) {
                        throw AuthException(403, "Book belongs to another user")
                    }

                    val updated = BookshelfItemsTable.update({
                        (BookshelfItemsTable.userId eq principal.userId) and
                            (BookshelfItemsTable.bookId eq req.bookId)
                    }) {
                        it[progressChapterIdx] = req.chapterIdx
                        it[progressCfi] = req.cfi
                        it[progressPct] = req.pct.coerceIn(0.0, 100.0)
                        it[progressTextPos] = req.textPos
                        it[lastReadAt] = now
                    }
                    if (updated == 0) {
                        BookshelfItemsTable.insert {
                            it[userId] = principal.userId
                            it[bookId] = req.bookId
                            it[progressChapterIdx] = req.chapterIdx
                            it[progressCfi] = req.cfi
                            it[progressPct] = req.pct.coerceIn(0.0, 100.0)
                            it[progressTextPos] = req.textPos
                            it[lastReadAt] = now
                        }
                    }
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }

        route("/local-books") {
            get {
                val principal = call.requireAuth()
                val list = transaction(db) {
                    BooksTable.selectAll()
                        .where {
                            (BooksTable.ownerId eq principal.userId) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .map { row ->
                            LocalBookDto(
                                id = row[BooksTable.id],
                                type = row[BooksTable.type],
                                name = row[BooksTable.name],
                                author = row[BooksTable.author],
                                fileSize = row[BooksTable.fileSize],
                                updatedAt = row[BooksTable.updatedAt],
                            )
                        }
                }
                call.respond(list)
            }

            post("/upload") {
                val principal = call.requireAuth()
                val multipart = call.receiveMultipart(formFieldLimit = config.maxUploadBytes)

                var originalName: String? = null
                var titleOverride: String? = null
                val tempFile = Files.createTempFile("online-reader-upload-", ".tmp")
                var receivedFile = false

                try {
                    multipart.forEachPart { part ->
                        try {
                            when (part) {
                                is PartData.FormItem -> {
                                    if (part.name == "title") titleOverride = part.value.trim().takeIf { it.isNotEmpty() }
                                }

                                is PartData.FileItem -> {
                                    if (!receivedFile) {
                                        originalName = part.originalFileName ?: "upload"
                                        Files.newOutputStream(tempFile).use { out ->
                                            val copied = part.provider().copyTo(out, limit = config.maxUploadBytes + 1)
                                            if (copied > config.maxUploadBytes) {
                                                throw BookValidationException("File exceeds upload limit of ${config.maxUploadBytes} bytes")
                                            }
                                        }
                                        receivedFile = true
                                    }
                                }

                                else -> Unit
                            }
                        } finally {
                            part.release()
                        }
                    }

                    val safeOriginal = originalName
                    if (!receivedFile || safeOriginal == null) {
                        throw BookValidationException("No file uploaded")
                    }
                    val ext = safeOriginal.substringAfterLast('.', "").lowercase()
                    val bookType = when (ext) {
                        "epub" -> {
                            epubValidator.validate(safeOriginal, tempFile)
                            "LOCAL_EPUB"
                        }

                        "txt" -> {
                            val size = Files.size(tempFile)
                            if (size <= 0L) throw BookValidationException("Uploaded TXT file is empty")
                            if (size > config.maxUploadBytes) {
                                throw BookValidationException("TXT size exceeds limit")
                            }
                            "LOCAL_TXT"
                        }

                        else -> throw BookValidationException("Only .txt and .epub files are supported")
                    }

                    val stored = bookStorage.storeValidatedTempFile(tempFile, ext)
                    val displayName = titleOverride ?: safeOriginal.substringBeforeLast('.').take(200)
                    val now = System.currentTimeMillis()

                    val bookId = transaction(db) {
                        val id = BooksTable.insert {
                            it[type] = bookType
                            it[ownerId] = principal.userId
                            it[name] = displayName
                            it[author] = ""
                            it[filePath] = stored.storedFilename
                            it[fileHash] = stored.sha256
                            it[fileSize] = stored.sizeBytes
                            it[updatedAt] = now
                        }[BooksTable.id]

                        BookshelfItemsTable.insert {
                            it[userId] = principal.userId
                            it[bookId] = id
                            it[lastReadAt] = now
                        }
                        id
                    }

                    call.respond(
                        HttpStatusCode.Created,
                        LocalBookDto(
                            id = bookId,
                            type = bookType,
                            name = displayName,
                            author = "",
                            fileSize = stored.sizeBytes,
                            updatedAt = now,
                        ),
                    )
                } finally {
                    Files.deleteIfExists(tempFile)
                }
            }

            // Supports HTTP Range requests (via PartialContent) for foliate-js EPUB streaming
            get("/{id}/file") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")

                val row = transaction(db) {
                    BooksTable.selectAll()
                        .where { (BooksTable.id eq id) and (BooksTable.ownerId eq principal.userId) }
                        .firstOrNull()
                } ?: throw AuthException(404, "Local book not found")

                val storedToken = row[BooksTable.filePath] ?: throw AuthException(404, "Book file missing")
                val file = bookStorage.resolveSafe(storedToken).toFile()
                if (!file.isFile) throw AuthException(404, "Stored file missing on disk")

                val mime = if (row[BooksTable.type] == "LOCAL_EPUB") "application/epub+zip" else "text/plain; charset=utf-8"
                call.response.header(HttpHeaders.ContentType, mime)
                call.respondFile(file)
            }

            get("/{id}/chapters") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = transaction(db) {
                    BooksTable.selectAll()
                        .where { (BooksTable.id eq id) and (BooksTable.ownerId eq principal.userId) }
                        .firstOrNull()
                } ?: throw AuthException(404, "Local book not found")

                if (row[BooksTable.type] != "LOCAL_TXT") {
                    throw AuthException(400, "Chapter indexing endpoint is only for LOCAL_TXT books")
                }

                val file = bookStorage.resolveSafe(row[BooksTable.filePath]!!)
                val charset = TxtChapterSplitter.detectCharset(file)
                val chapters = TxtChapterSplitter.indexChapters(file, charset)
                call.respond(chapters)
            }

            get("/{id}/chapters/{idx}") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val idx = call.parameters["idx"]?.toIntOrNull() ?: throw AuthException(400, "Invalid chapter index")
                val row = transaction(db) {
                    BooksTable.selectAll()
                        .where { (BooksTable.id eq id) and (BooksTable.ownerId eq principal.userId) }
                        .firstOrNull()
                } ?: throw AuthException(404, "Local book not found")

                if (row[BooksTable.type] != "LOCAL_TXT") {
                    throw AuthException(400, "Chapter reader endpoint is only for LOCAL_TXT books")
                }

                val file = bookStorage.resolveSafe(row[BooksTable.filePath]!!)
                val charset = TxtChapterSplitter.detectCharset(file)
                val chapters = TxtChapterSplitter.indexChapters(file, charset)
                val chapter = chapters.getOrNull(idx) ?: throw AuthException(404, "Chapter not found")
                val content = TxtChapterSplitter.readChapter(file, charset, chapter)
                call.respond(TxtChapterContentResponse(index = chapter.index, title = chapter.title, content = content))
            }
        }
    }

    // Optional SPA static assets fallback when serving built web/dist
    val webDir = config.staticWebDir?.toFile()
    if (webDir != null && webDir.isDirectory) {
        staticFiles("/", webDir) {
            default("index.html")
            fallback { path, call ->
                if (!path.startsWith("api/")) {
                    val index = webDir.resolve("index.html")
                    if (index.isFile) {
                        call.respondFile(index)
                    }
                }
            }
        }
    }
}

private fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun escapeJson(value: String): String {
    val sb = StringBuilder(value.length + 2).append('"')
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> sb.append(ch)
        }
    }
    return sb.append('"').toString()
}
