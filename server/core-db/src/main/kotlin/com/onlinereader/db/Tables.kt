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
    val lastCheckedAt = long("last_checked_at").nullable()
    val lastCheckStatus = varchar("last_check_status", 32).nullable()
    val lastCheckError = text("last_check_error").nullable()
    val lastCheckLatencyMs = integer("last_check_latency_ms").nullable()
    val consecutiveCheckFailures = integer("consecutive_check_failures").default(0)
    val autoDisabledAt = long("auto_disabled_at").nullable()
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, scope, ownerId)
        index(isUnique = false, sourceUrl)
        index(
            customIndexName = "idx_book_sources_search_rank",
            isUnique = false,
            scope,
            enabled,
            lastCheckStatus,
            lastCheckLatencyMs,
        )
        index(
            customIndexName = "idx_book_sources_private_rank",
            isUnique = false,
            ownerId,
            enabled,
            lastCheckStatus,
            lastCheckLatencyMs,
        )
        // Partial unique indexes (idx_book_sources_public_url on (source_url) WHERE scope = 'PUBLIC'
        // and idx_book_sources_private_owner_url on (owner_id, source_url) WHERE scope = 'PRIVATE')
        // are created in DatabaseFactory.ensureMigrations() so SQLite/PostgreSQL DDL stays identical
        // and legacy duplicate rows are checked safely before index creation.
    }
}

object UserSourceStateTable : Table("user_source_state") {
    val userId = long("user_id").references(UsersTable.id)
    val sourceId = long("source_id").references(BookSourcesTable.id)
    val cookiesEnc = text("cookies_enc").nullable()
    val variablesJson = text("variables_json").nullable()
    val variablesEnc = text("variables_enc").nullable()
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
    val lastCheckedAt = long("last_checked_at").nullable()
    val lastCheckError = text("last_check_error").nullable()
    val latestChapterCount = integer("latest_chapter_count").nullable()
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
    val lastSeenChapterCount = integer("last_seen_chapter_count").nullable()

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

object SourceSubscriptionsTable : Table("source_subscriptions") {
    val id = long("id").autoIncrement()
    val scope = varchar("scope", 16) // PUBLIC | PRIVATE
    val ownerId = long("owner_id").references(UsersTable.id).nullable()
    val name = varchar("name", 255)
    val subscriptionUrl = varchar("subscription_url", 1024)
    val enabled = bool("enabled").default(true)
    val syncIntervalMinutes = integer("sync_interval_minutes").default(360)
    val lastSyncedAt = long("last_synced_at").nullable()
    val lastStatus = varchar("last_status", 32).nullable()
    val lastError = text("last_error").nullable()
    val lastAddedCount = integer("last_added_count").default(0)
    val lastUpdatedCount = integer("last_updated_count").default(0)
    val lastHash = varchar("last_hash", 64).nullable()
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, scope, ownerId)
        index(isUnique = false, enabled)
    }
}

object ApiKeysTable : Table("api_keys") {
    val id = long("id").autoIncrement()
    val userId = long("user_id").references(UsersTable.id)
    val name = varchar("name", 128)
    val keyPrefix = varchar("key_prefix", 32)
    val keyHash = varchar("key_hash", 64).uniqueIndex()
    val scopes = varchar("scopes", 512)
    val lastUsedAt = long("last_used_at").nullable()
    val expiresAt = long("expires_at").nullable()
    val revoked = bool("revoked").default(false)
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, userId)
    }
}

object UserHighlightsTable : Table("user_highlights") {
    val id = long("id").autoIncrement()
    val userId = long("user_id").references(UsersTable.id)
    val bookId = long("book_id").references(BooksTable.id)
    val chapterIdx = integer("chapter_idx")
    val startLocator = text("start_locator")
    val endLocator = text("end_locator").nullable()
    val excerpt = text("excerpt")
    val note = text("note").nullable()
    val color = varchar("color", 24).default("amber")
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(customIndexName = "idx_user_highlights_user_book", isUnique = false, userId, bookId)
        index(customIndexName = "idx_user_highlights_book_id", isUnique = false, bookId)
    }
}

object ReadingDailyStatsTable : Table("reading_daily_stats") {
    val userId = long("user_id").references(UsersTable.id)
    val statDate = varchar("stat_date", 10) // YYYY-MM-DD
    val bookId = long("book_id").references(BooksTable.id)
    val durationSeconds = integer("duration_seconds").default(0)
    val chaptersRead = integer("chapters_read").default(0)
    val charsRead = long("chars_read").default(0L)
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(userId, statDate, bookId)

    init {
        index(customIndexName = "idx_reading_daily_stats_user_date", isUnique = false, userId, statDate)
        index(customIndexName = "idx_reading_daily_stats_book_id", isUnique = false, bookId)
    }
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
    SourceSubscriptionsTable,
    ApiKeysTable,
    UserHighlightsTable,
    ReadingDailyStatsTable,
)
