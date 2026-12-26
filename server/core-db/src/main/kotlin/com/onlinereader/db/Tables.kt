package com.onlinereader.db

import org.jetbrains.exposed.v1.core.Table

object UsersTable : Table("users") {
    val id = long("id").autoIncrement()
    val username = varchar("username", 64).uniqueIndex()
    val passwordHash = varchar("password_hash", 255)
    val role = varchar("role", 16) // ADMIN | USER
    val quotaBytes = long("quota_bytes").default(200L * 1024 * 1024)
    val disabled = bool("disabled").default(false)
    val tokenVersion = integer("token_version").default(0)
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(id)
}

object InviteCodesTable : Table("invite_codes") {
    val code = varchar("code", 64)
    val maxUses = integer("max_uses").default(1)
    val usedCount = integer("used_count").default(0)
    val expiresAt = long("expires_at").nullable()
    val createdBy = long("created_by").references(UsersTable.id)

    override val primaryKey = PrimaryKey(code)
}

object BookSourcesTable : Table("book_sources") {
    val id = long("id").autoIncrement()
    val scope = varchar("scope", 16) // PUBLIC | PRIVATE
    val ownerId = long("owner_id").references(UsersTable.id).nullable()
    val sourceUrl = varchar("source_url", 512)
    val name = varchar("name", 255)
    val groupName = varchar("group_name", 255).nullable()
    val rawJson = text("raw_json")
    val sourceHash = varchar("source_hash", 64)
    val enabled = bool("enabled").default(true)
    val healthScore = double("health_score").default(100.0)
    val avgLatencyMs = integer("avg_latency_ms").default(0)
    val failStreak = integer("fail_streak").default(0)
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, scope, ownerId)
        index(isUnique = false, sourceUrl)
    }
}

object UserSourceStateTable : Table("user_source_state") {
    val userId = long("user_id").references(UsersTable.id)
    val sourceId = long("source_id").references(BookSourcesTable.id)
    val cookiesEnc = text("cookies_enc").nullable()
    val variablesJson = text("variables_json").nullable()
    val loginHeaderEnc = text("login_header_enc").nullable()
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(userId, sourceId)
}

object BooksTable : Table("books") {
    val id = long("id").autoIncrement()
    val type = varchar("type", 16) // ONLINE | LOCAL_TXT | LOCAL_EPUB
    val ownerId = long("owner_id").references(UsersTable.id).nullable()
    val sourceId = long("source_id").references(BookSourcesTable.id).nullable()
    val bookUrl = varchar("book_url", 1024).nullable()
    val name = varchar("name", 255)
    val author = varchar("author", 255).default("")
    val coverUrl = varchar("cover_url", 1024).nullable()
    val intro = text("intro").nullable()
    val filePath = varchar("file_path", 512).nullable()
    val fileHash = varchar("file_hash", 64).nullable()
    val fileSize = long("file_size").default(0L)
    val latestChapter = varchar("latest_chapter", 255).nullable()
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, type, ownerId)
    }
}

object BookshelfItemsTable : Table("bookshelf_items") {
    val userId = long("user_id").references(UsersTable.id)
    val bookId = long("book_id").references(BooksTable.id)
    val groupName = varchar("group_name", 128).default("default")
    val progressChapterIdx = integer("progress_chapter_idx").default(0)
    val progressCfi = varchar("progress_cfi", 512).nullable()
    val progressPct = double("progress_pct").default(0.0)
    val progressTextPos = integer("progress_text_pos").default(0)
    val lastReadAt = long("last_read_at")
    val hasUpdate = bool("has_update").default(false)

    override val primaryKey = PrimaryKey(userId, bookId)
}

object ChapterCacheTable : Table("chapter_cache") {
    val cacheKey = varchar("cache_key", 128)
    val bookKey = varchar("book_key", 128).index()
    val chapterIdx = integer("chapter_idx")
    val title = varchar("title", 512)
    val contentZstd = binary("content_zstd")
    val fetchedAt = long("fetched_at")

    override val primaryKey = PrimaryKey(cacheKey)
}

object UserBookmarksTable : Table("user_bookmarks") {
    val id = long("id").autoIncrement()
    val userId = long("user_id").references(UsersTable.id)
    val bookId = long("book_id").references(BooksTable.id)
    val chapterIdx = integer("chapter_idx")
    val locator = varchar("locator", 512)
    val excerpt = text("excerpt").nullable()
    val note = text("note").nullable()
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, userId, bookId)
    }
}

object BootstrapLockTable : Table("bootstrap_lock") {
    val id = integer("id")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

val ALL_TABLES = arrayOf(
    UsersTable,
    InviteCodesTable,
    BookSourcesTable,
    UserSourceStateTable,
    BooksTable,
    BookshelfItemsTable,
    ChapterCacheTable,
    UserBookmarksTable,
    BootstrapLockTable,
)
