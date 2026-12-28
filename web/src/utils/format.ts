import { sanitizeExportFilename } from './exportAnnotations.ts'

export function formatSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`
}

export function formatRelativeTime(timestampMs: number, nowMs = Date.now()): string {
  if (!timestampMs || !Number.isFinite(timestampMs)) return '未知'
  const diffSec = Math.floor((nowMs - timestampMs) / 1000)
  if (diffSec < 0) return '刚刚'
  if (diffSec < 60) return '刚刚'
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)} 分钟前`
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)} 小时前`
  if (diffSec < 86400 * 30) return `${Math.floor(diffSec / 86400)} 天前`
  return new Date(timestampMs).toLocaleDateString('zh-CN')
}

export function formatDateTime(timestampMs: number | null): string {
  if (!timestampMs || !Number.isFinite(timestampMs)) return '永不过期'
  return new Date(timestampMs).toLocaleString('zh-CN', { hour12: false })
}

export function formatPct(pct: number): string {
  if (!Number.isFinite(pct)) return '0.0%'
  const clamped = Math.max(0, Math.min(100, pct))
  return `${clamped.toFixed(1)}%`
}

/**
 * Splits chapter text strictly into trimmed plain-text paragraphs for XSS-safe Vue interpolation.
 * Strips null bytes and collapses blank lines without interpreting any HTML markup.
 */
export function splitParagraphs(content: string): string[] {
  if (!content) return []
  return content
    .replace(/\u0000/g, '')
    .split(/\r?\n/)
    .map((line) => line.replace(/^[\t \u3000]+|[\t \u3000]+$/g, ''))
    .filter((line) => line.length > 0)
}

/**
 * Normalizes whitespace (including full-width spaces and NBSP) for heading comparison.
 */
export function normalizeHeadingText(text: string): string {
  return text.replace(/[\s\u3000\u00a0]+/g, ' ').trim()
}

/**
 * Drops the first non-empty paragraph when it duplicates the chapter title verbatim
 * (after whitespace normalization). Belt-and-suspenders companion to backend trimming.
 */
export function stripLeadingDuplicateHeading(
  chapterTitle: string,
  paragraphs: ReadonlyArray<string>,
): string[] {
  const normalizedTitle = normalizeHeadingText(chapterTitle)
  if (!normalizedTitle || paragraphs.length === 0) {
    return [...paragraphs]
  }
  const firstNonEmptyIdx = paragraphs.findIndex((p) => normalizeHeadingText(p).length > 0)
  if (firstNonEmptyIdx === -1) {
    return [...paragraphs]
  }
  if (normalizeHeadingText(paragraphs[firstNonEmptyIdx] ?? '') === normalizedTitle) {
    return paragraphs.slice(firstNonEmptyIdx + 1)
  }
  return [...paragraphs]
}

/**
 * Formats a cache hit rate from either a [0..1] fraction, [0..100] percentage,
 * or raw hits/misses counts.
 */
export function formatHitRate(
  rate?: number | null,
  hits?: number | null,
  misses?: number | null,
): string {
  if (typeof rate === 'number' && Number.isFinite(rate)) {
    const pct = rate <= 1 && rate >= 0 ? rate * 100 : rate
    return formatPct(pct)
  }
  const h = typeof hits === 'number' && Number.isFinite(hits) ? Math.max(0, hits) : 0
  const m = typeof misses === 'number' && Number.isFinite(misses) ? Math.max(0, misses) : 0
  const total = h + m
  if (total <= 0) return '—'
  return formatPct((h / total) * 100)
}

/**
 * Allows only safe http/https or same-origin relative URLs for book cover images.
 */
export function sanitizeImageUrl(url: string | null | undefined): string | null {
  if (!url) return null
  const trimmed = url.trim()
  if (!trimmed) return null
  if (trimmed.startsWith('/') && !trimmed.startsWith('//')) {
    return trimmed
  }
  try {
    const parsed = new URL(trimmed)
    if (parsed.protocol === 'https:' || parsed.protocol === 'http:') {
      return parsed.href
    }
    return null
  } catch {
    return null
  }
}

export interface ParsedSourceEntry {
  name: string
  sourceUrl: string
  groupName?: string
  enabled: boolean
  rawJson: string
}

/**
 * Parses a single Legado 3.0 book source JSON object or an array of book source objects.
 * Returns normalized entries ready for single or batch import.
 */
export function parseSourceImportJson(input: string): ParsedSourceEntry[] {
  const trimmed = input.trim()
  if (!trimmed) {
    throw new Error('JSON 内容不能为空')
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed)
  } catch (err) {
    const detail = err instanceof Error ? err.message : '语法错误'
    throw new Error(`JSON 解析失败：${detail}`)
  }

  const list = Array.isArray(parsed) ? parsed : [parsed]
  if (list.length === 0) {
    throw new Error('JSON 数组中没有书源条目')
  }

  const entries: ParsedSourceEntry[] = []
  for (let i = 0; i < list.length; i += 1) {
    const item = list[i]
    if (!item || typeof item !== 'object' || Array.isArray(item)) {
      throw new Error(`第 ${i + 1} 条书源不是有效的 JSON 对象`)
    }
    const obj = item as Record<string, unknown>
    const rawName = obj.bookSourceName ?? obj.name
    const rawUrl = obj.bookSourceUrl ?? obj.sourceUrl
    const rawGroup = obj.bookSourceGroup ?? obj.groupName
    const rawEnabled = obj.enabled

    const name = typeof rawName === 'string' ? rawName.trim() : ''
    const sourceUrl = typeof rawUrl === 'string' ? rawUrl.trim() : ''
    if (!name || !sourceUrl) {
      throw new Error(`第 ${i + 1} 条书源缺少 bookSourceName/name 或 bookSourceUrl/sourceUrl`)
    }
    if (!/^https?:\/\//i.test(sourceUrl)) {
      throw new Error(`第 ${i + 1} 条书源 URL 必须以 http:// 或 https:// 开头`)
    }

    const groupName = typeof rawGroup === 'string' && rawGroup.trim() ? rawGroup.trim() : undefined
    const enabled = typeof rawEnabled === 'boolean' ? rawEnabled : true

    entries.push({
      name,
      sourceUrl,
      groupName,
      enabled,
      rawJson: JSON.stringify(obj, null, 2),
    })
  }

  return entries
}

/** Deterministic pastel gradient palette for generated typographic covers. */
const COVER_PALETTES: ReadonlyArray<readonly [string, string]> = [
  ['#1e3a5f', '#3b82f6'],
  ['#14532d', '#16a34a'],
  ['#581c87', '#9333ea'],
  ['#7c2d12', '#ea580c'],
  ['#134e4a', '#0d9488'],
  ['#4c1d95', '#6366f1'],
  ['#7f1d1d', '#dc2626'],
  ['#334155', '#64748b'],
]

export function getBookCoverGradient(seed: string): string {
  let hash = 0
  for (let i = 0; i < seed.length; i += 1) {
    hash = (hash * 31 + seed.charCodeAt(i)) | 0
  }
  const palette = COVER_PALETTES[Math.abs(hash) % COVER_PALETTES.length] ?? COVER_PALETTES[0]
  return `linear-gradient(145deg, ${palette[0]} 0%, ${palette[1]} 100%)`
}

/**
 * Clamps a source debugger page input to an integer within [min, max], defaulting to 1.
 */
export function clampDebugPage(raw: unknown, min = 1, max = 50): number {
  const num = typeof raw === 'number' ? raw : Number(raw)
  if (!Number.isFinite(num)) return min
  return Math.min(max, Math.max(min, Math.trunc(num)))
}

/**
 * Builds query params for router.replace after switching book source,
 * preserving unrelated string query values and the caller's best-effort chapter index.
 */
export function buildSwitchedReaderQuery(
  currentQuery: Readonly<Record<string, unknown>>,
  switched: { type?: string; name?: string; progressChapterIdx?: number },
  fallbackType: string,
  fallbackTitle: string,
  currentChapterIdx: number,
): Record<string, string> {
  const next: Record<string, string> = {}
  for (const [k, v] of Object.entries(currentQuery)) {
    if (typeof v === 'string') next[k] = v
  }
  next.type = switched.type || fallbackType
  const title = switched.name || fallbackTitle
  if (title) next.title = title
  else delete next.title
  const chapterIdx = Number.isInteger(currentChapterIdx)
    ? currentChapterIdx
    : (switched.progressChapterIdx ?? 0)
  next.chapter = String(Math.max(0, chapterIdx))
  return next
}

/**
 * Formats a reading duration in seconds into a concise Chinese human-readable label.
 */
export function formatReadingDuration(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) return '0 分钟'
  const totalSec = Math.round(seconds)
  if (totalSec < 60) return `${totalSec} 秒`
  const totalMin = Math.floor(totalSec / 60)
  if (totalMin < 60) return `${totalMin} 分钟`
  const hours = Math.floor(totalMin / 60)
  const remMin = totalMin % 60
  return remMin > 0 ? `${hours} 小时 ${remMin} 分钟` : `${hours} 小时`
}

/**
 * Formats a character count for reading stats cards.
 */
export function formatCharCount(chars: number): string {
  if (!Number.isFinite(chars) || chars <= 0) return '0 字'
  const safe = Math.round(chars)
  if (safe < 10000) return `${safe} 字`
  return `${(safe / 10000).toFixed(1)} 万字`
}

export type SourceProbeStatusValue = 'OK' | 'EMPTY' | 'ERROR' | 'TIMEOUT' | 'SSRF_BLOCKED'
export type ProbeFilterValue = 'ALL' | 'OK' | 'FAILING' | 'AUTO_DISABLED' | 'NEVER'

export interface ProbeStatusMeta {
  key: 'AUTO_DISABLED' | 'OK' | 'EMPTY' | 'TIMEOUT' | 'SSRF_BLOCKED' | 'ERROR' | 'NEVER'
  label: string
  badgeClass: string
  tone: 'ok' | 'warn' | 'danger' | 'muted'
  isFailing: boolean
  isAutoDisabled: boolean
}

export interface ProbeFilterableSource {
  enabled: boolean
  lastCheckStatus?: SourceProbeStatusValue | null
  autoDisabledAt?: number | null
}

/**
 * Resolves display metadata for a source's probe/auto-disable state.
 * Auto-disabled sources (`autoDisabledAt != null && !enabled`) take precedence over raw status;
 * manually disabled sources (`autoDisabledAt == null && !enabled`) keep their probe status.
 */
export function getProbeStatusMeta(
  status?: SourceProbeStatusValue | null,
  autoDisabledAt?: number | null,
  enabled = true,
): ProbeStatusMeta {
  if (autoDisabledAt != null && !enabled) {
    return {
      key: 'AUTO_DISABLED',
      label: '自动停用',
      badgeClass: 'badge-danger',
      tone: 'danger',
      isFailing: true,
      isAutoDisabled: true,
    }
  }
  switch (status) {
    case 'OK':
      return {
        key: 'OK',
        label: '正常',
        badgeClass: 'badge-ok',
        tone: 'ok',
        isFailing: false,
        isAutoDisabled: false,
      }
    case 'EMPTY':
      return {
        key: 'EMPTY',
        label: '空结果',
        badgeClass: 'badge-warn',
        tone: 'warn',
        isFailing: true,
        isAutoDisabled: false,
      }
    case 'TIMEOUT':
      return {
        key: 'TIMEOUT',
        label: '超时',
        badgeClass: 'badge-warn',
        tone: 'warn',
        isFailing: true,
        isAutoDisabled: false,
      }
    case 'SSRF_BLOCKED':
      return {
        key: 'SSRF_BLOCKED',
        label: 'SSRF 拦截',
        badgeClass: 'badge-danger',
        tone: 'danger',
        isFailing: true,
        isAutoDisabled: false,
      }
    case 'ERROR':
      return {
        key: 'ERROR',
        label: '失败',
        badgeClass: 'badge-danger',
        tone: 'danger',
        isFailing: true,
        isAutoDisabled: false,
      }
    default:
      return {
        key: 'NEVER',
        label: '未测',
        badgeClass: 'badge-muted',
        tone: 'muted',
        isFailing: false,
        isAutoDisabled: false,
      }
  }
}

/**
 * Matches a book source against a probe status filter pill.
 */
export function matchesProbeFilter(
  source: ProbeFilterableSource,
  filter: ProbeFilterValue,
): boolean {
  if (filter === 'ALL') return true
  const meta = getProbeStatusMeta(source.lastCheckStatus, source.autoDisabledAt, source.enabled)
  if (filter === 'AUTO_DISABLED') return meta.isAutoDisabled
  if (filter === 'OK') return meta.key === 'OK'
  if (filter === 'FAILING') return !meta.isAutoDisabled && meta.isFailing
  if (filter === 'NEVER') return meta.key === 'NEVER'
  return true
}

/**
 * Formats a concise Chinese "next sync" hint for a source subscription row.
 */
export function formatNextSyncLabel(
  lastSyncedAt: number | null | undefined,
  syncIntervalMinutes: number,
  enabled: boolean,
  nowMs = Date.now(),
): string {
  if (!enabled) return '已停用'
  if (!Number.isFinite(syncIntervalMinutes) || syncIntervalMinutes <= 0) return '手动'
  if (!lastSyncedAt || !Number.isFinite(lastSyncedAt) || lastSyncedAt <= 0) return '待同步'
  const nextAt = lastSyncedAt + syncIntervalMinutes * 60_000
  const remainingMs = nextAt - nowMs
  if (remainingMs <= 0) return '待同步'
  const remainingSec = Math.ceil(remainingMs / 1000)
  if (remainingSec < 60) return '约 1 分钟内'
  const remainingMin = Math.round(remainingMs / 60_000)
  if (remainingMin < 60) return `约 ${Math.max(1, remainingMin)} 分钟后`
  const remainingHours = Math.round(remainingMs / 3_600_000)
  if (remainingHours < 24) return `约 ${Math.max(1, remainingHours)} 小时后`
  const remainingDays = Math.round(remainingMs / 86_400_000)
  return `约 ${Math.max(1, remainingDays)} 天后`
}

export interface FallbackBadgeInput {
  fallbackUsed?: boolean
  fallbackSourceName?: string | null
  fallbackReason?: string | null
  originalSourceName?: string | null
}

/**
 * Formats a concise pill label when a chapter was served via silent fallback.
 * Returns null when fallback was not used.
 */
export function formatFallbackBadge(chapter: FallbackBadgeInput | null | undefined): string | null {
  if (!chapter || !chapter.fallbackUsed) return null
  const source = (chapter.fallbackSourceName ?? '').replace(/[\u0000-\u001f\u007f]/g, '').trim()
  if (source) return `已自动补章 · 来自 ${source}`
  return '已自动补章'
}

export const EXPORT_DEFAULT_CHAPTERS = 200
export const EXPORT_MAX_CHAPTERS = 5000

export const EXPORT_CHAPTER_PRESETS: ReadonlyArray<{ value: number; label: string }> = [
  { value: 50, label: '50 章' },
  { value: 200, label: '200 章' },
  { value: 500, label: '500 章' },
  { value: 1000, label: '1000 章' },
  { value: 2000, label: '2000 章' },
  { value: 5000, label: '5000 章' },
]

/**
 * Clamps an export chapter limit to an integer within [1, 5000], falling back to 200 for invalid input.
 */
export function clampExportChapters(
  raw: unknown,
  fallback = EXPORT_DEFAULT_CHAPTERS,
): number {
  if (raw === null || raw === undefined || typeof raw === 'boolean') return fallback
  if (typeof raw === 'string' && raw.trim() === '') return fallback
  const num = typeof raw === 'number' ? raw : Number(raw)
  if (!Number.isFinite(num)) return fallback
  return Math.min(EXPORT_MAX_CHAPTERS, Math.max(1, Math.trunc(num)))
}

export interface ArchiveSummaryInput {
  archivedChapters: number
  skippedChapters: number
  failedChapters: number
  fallbackChapters: number
}

function nonNegInt(value: number): number {
  return Number.isFinite(value) ? Math.max(0, Math.trunc(value)) : 0
}

/**
 * Formats a concise Chinese summary line for a completed online-book export job.
 */
export function formatArchiveSummary(res: ArchiveSummaryInput): string {
  const archived = nonNegInt(res.archivedChapters)
  const fallback = nonNegInt(res.fallbackChapters)
  const skipped = nonNegInt(res.skippedChapters)
  const failed = nonNegInt(res.failedChapters)
  return `已导出 ${archived} 章 · 补章 ${fallback} · 跳过 ${skipped} · 失败 ${failed}`
}

export type BookCacheModeValue = 'AFTER' | 'ALL_UNCACHED' | 'RETRY_FAILED'

export interface CacheRangePreviewInput {
  mode: BookCacheModeValue
  startIndex: number
  count?: number
  totalCount: number
  cachedCount?: number
}

export interface CacheRangePreview {
  startIndex: number
  endIndex: number
  plannedCount: number
  label: string
}

/**
 * Computes a human-readable chapter range preview for an offline cache preset.
 */
export function computeCacheRangePreview(input: CacheRangePreviewInput): CacheRangePreview {
  const total = nonNegInt(input.totalCount)
  if (input.mode === 'RETRY_FAILED') {
    const planned =
      typeof input.count === 'number' && Number.isFinite(input.count)
        ? nonNegInt(input.count)
        : 0
    return {
      startIndex: 0,
      endIndex: total,
      plannedCount: planned,
      label: planned > 0 ? `重试失败章（${planned} 章）` : '重试失败章',
    }
  }
  if (input.mode === 'ALL_UNCACHED') {
    const rawStart = Number.isFinite(input.startIndex) ? Math.max(0, Math.trunc(input.startIndex)) : 0
    const start = total > 0 ? Math.min(rawStart, Math.max(0, total - 1)) : rawStart
    const cached = Math.min(total, nonNegInt(input.cachedCount ?? 0))
    const remaining = Math.max(0, total - cached)
    if (total > 0) {
      return {
        startIndex: start,
        endIndex: total,
        plannedCount: remaining,
        label:
          start > 0
            ? `优先从第 ${start + 1} 章往后，再补齐前面（约 ${remaining} 章）`
            : `全部未缓存（约 ${remaining} 章）`,
      }
    }
    return {
      startIndex: start,
      endIndex: 0,
      plannedCount: 0,
      label: start > 0 ? `优先从第 ${start + 1} 章往后，再补齐前面` : '全部未缓存',
    }
  }
  const rawStart = Number.isFinite(input.startIndex) ? Math.max(0, Math.trunc(input.startIndex)) : 0
  const count =
    typeof input.count === 'number' && Number.isFinite(input.count)
      ? Math.max(1, Math.trunc(input.count))
      : 50
  if (total <= 0) {
    return {
      startIndex: rawStart,
      endIndex: rawStart + count,
      plannedCount: count,
      label: `第 ${rawStart + 1} - ${rawStart + count} 章（共 ${count} 章）`,
    }
  }
  const start = Math.min(rawStart, total)
  const end = Math.min(total, start + count)
  const planned = Math.max(0, end - start)
  if (planned === 0) {
    return {
      startIndex: start,
      endIndex: end,
      plannedCount: 0,
      label: '已到最后一章，无可缓存范围',
    }
  }
  return {
    startIndex: start,
    endIndex: end,
    plannedCount: planned,
    label: `第 ${start + 1} - ${end} 章（共 ${planned} 章）`,
  }
}

export interface CacheJobProgressInput {
  running?: boolean
  cancelled?: boolean
  total: number
  processed: number
  cached?: number
  skipped?: number
  failed?: number
  errorMessage?: string | null
}

/**
 * Formats live or terminal progress text for an in-place offline book cache job.
 */
export function formatCacheProgressText(
  job: CacheJobProgressInput | null | undefined,
): string {
  if (!job) return '暂无缓存任务'
  const total = nonNegInt(job.total)
  const rawProcessed = nonNegInt(job.processed)
  const processed = total > 0 ? Math.min(total, rawProcessed) : rawProcessed
  const cached = nonNegInt(job.cached ?? 0)
  const skipped = nonNegInt(job.skipped ?? 0)
  const failed = nonNegInt(job.failed ?? 0)
  const counts = `新增 ${cached} · 跳过 ${skipped} · 失败 ${failed}`
  const cleanErr = (job.errorMessage ?? '').replace(/[\u0000-\u001f\u007f]/g, '').trim()

  if (job.running) {
    const prefix = job.cancelled ? '取消中' : '缓存中'
    return `${prefix} ${processed} / ${total} · ${counts}`
  }
  if (job.cancelled) {
    return `已取消（${processed} / ${total}）· ${counts}`
  }
  if (cleanErr) {
    return `缓存异常（${processed} / ${total}）：${cleanErr} · ${counts}`
  }
  return `缓存完成（${processed} / ${total}）· ${counts}`
}

export interface CacheSpeedEtaInput {
  running?: boolean
  total: number
  processed: number
  cached?: number
  failed?: number
  startedAt: number
  finishedAt?: number | null
}

/**
 * Formats effective cache throughput and remaining ETA from fetched chapters (cached + failed).
 * Skipped-only instant chapters and short elapsed windows (< 1s) return null to avoid misleading spikes.
 */
export function formatCacheSpeedEta(
  job: CacheSpeedEtaInput | null | undefined,
  nowMs = Date.now(),
): string | null {
  if (!job || job.running === false) return null
  if (job.finishedAt != null && Number.isFinite(job.finishedAt) && job.finishedAt > 0) return null
  if (!Number.isFinite(nowMs) || !Number.isFinite(job.startedAt) || job.startedAt <= 0) return null

  const elapsedSec = (nowMs - job.startedAt) / 1000
  if (!Number.isFinite(elapsedSec) || elapsedSec < 1) return null

  const total = nonNegInt(job.total)
  const processed = nonNegInt(job.processed)
  if (total <= 0 || processed >= total) return null

  const fetched = nonNegInt(job.cached ?? 0) + nonNegInt(job.failed ?? 0)
  if (fetched <= 0) return null

  const speed = fetched / elapsedSec
  if (!Number.isFinite(speed) || speed <= 0) return null

  const speedLabel =
    speed >= 0.1 ? `${speed.toFixed(1)} 章/秒` : `${(speed * 60).toFixed(1)} 章/分`
  const remaining = total - processed
  const etaSec = Math.max(1, Math.ceil(remaining / speed))

  let etaLabel: string
  if (etaSec < 60) {
    etaLabel = `预计剩余 ${etaSec} 秒`
  } else if (etaSec < 3600) {
    const mins = Math.floor(etaSec / 60)
    const secs = etaSec % 60
    etaLabel = secs > 0 ? `预计剩余 ${mins} 分 ${secs} 秒` : `预计剩余 ${mins} 分`
  } else {
    const hours = Math.floor(etaSec / 3600)
    const remMins = Math.floor((etaSec % 3600) / 60)
    etaLabel = remMins > 0 ? `预计剩余 ${hours} 小时 ${remMins} 分` : `预计剩余 ${hours} 小时`
  }

  return `${speedLabel} · ${etaLabel}`
}

export interface CacheCooldownHintInput {
  rateLimited?: boolean
  cooldownRemainingMs?: number | null
}

/**
 * Formats a calm Chinese hint when source rate-limiting triggers adaptive backoff/cooldown.
 * Returns null when neither rateLimited nor a positive cooldownRemainingMs is active.
 */
export function formatCooldownHint(
  job: CacheCooldownHintInput | null | undefined,
): string | null {
  if (!job) return null
  const rawRemaining = job.cooldownRemainingMs
  const remainingMs =
    typeof rawRemaining === 'number' && Number.isFinite(rawRemaining) && rawRemaining > 0
      ? rawRemaining
      : 0
  if (!job.rateLimited && remainingMs <= 0) return null
  if (remainingMs > 0) {
    const remainingSec = Math.max(1, Math.ceil(remainingMs / 1000))
    return `触发源站限流，已自动降速冷却（剩余 ${remainingSec}s）`
  }
  return '触发源站限流，已自动降速冷却'
}

/**
 * Builds a sanitized .epub or .txt filename for downloading a local book blob.
 */
export function buildLocalBookDownloadName(
  title: string,
  type: 'LOCAL_EPUB' | 'LOCAL_TXT' | 'EPUB' | 'TXT',
): string {
  const ext: 'epub' | 'txt' = type === 'LOCAL_EPUB' || type === 'EPUB' ? 'epub' : 'txt'
  const raw = (title ?? '').trim()
  const suffixRe = new RegExp(`\\.${ext}$`, 'i')
  const base = raw.replace(suffixRe, '')
  return sanitizeExportFilename(base, ext, 'book')
}

export interface SearchResultLike {
  key: string
  sourceId?: number | null
  bookUrl?: string | null
  name: string
  author: string
  coverUrl?: string | null
  intro?: string | null
  latestChapter?: string | null
  latencyMs?: number | null
  healthScore?: number | null
}

export interface AggregatedSearchGroup<T extends SearchResultLike = SearchResultLike> {
  key: string
  name: string
  author: string
  coverUrl: string | null
  intro: string | null
  latestChapter: string | null
  primary: T
  alternates: T[]
  sourceCount: number
}

const AUTHOR_LEADING_PREFIX_RE = /^(?:作\s*者\s*[:：/／]\s*|文\s*[:：/／]\s*|[:：]+\s*)/

/**
 * Conservatively normalizes a book author string for display and title+author aggregation:
 * - Strips control / zero-width characters, collapses whitespace runs, and trims.
 * - Strips leading label prefixes such as "作者：", "作者:", "作 者：", "文/", "文：",
 *   or bare leading "：" / ":".
 * - Strips a single trailing "著" only when non-empty text precedes it ("著" alone stays "著",
 *   and suffixes like "蛊真人x" remain intact).
 */
export function cleanAuthorDisplay(value?: string | null): string {
  if (typeof value !== 'string') return ''
  let cleaned = value
    .replace(/[\u0000-\u001f\u007f\u200b-\u200d\ufeff]/g, '')
    .replace(/[\s\u3000\u00a0]+/g, ' ')
    .trim()
  while (cleaned.length > 0) {
    const next = cleaned.replace(AUTHOR_LEADING_PREFIX_RE, '').trim()
    if (next === cleaned) break
    cleaned = next
  }
  if (!cleaned) return ''
  const withoutTrailingZhu = cleaned.replace(/著$/, '').trim()
  if (withoutTrailingZhu.length > 0) {
    cleaned = withoutTrailingZhu
  }
  return cleaned
}

function normalizeBookIdentityPart(value: string | null | undefined): string {
  return (value ?? '')
    .normalize('NFKC')
    .replace(/[\u0000-\u001f\u007f\u200b-\u200d\ufeff]/g, '')
    .replace(/[\s\u3000\u00a0]+/g, ' ')
    .trim()
    .toLowerCase()
}

function compareSearchCandidates<T extends SearchResultLike>(
  a: { item: T; order: number },
  b: { item: T; order: number },
): number {
  const hasHealthA = typeof a.item.healthScore === 'number' && Number.isFinite(a.item.healthScore)
  const hasHealthB = typeof b.item.healthScore === 'number' && Number.isFinite(b.item.healthScore)
  if (hasHealthA !== hasHealthB) return hasHealthA ? -1 : 1
  if (hasHealthA && hasHealthB && a.item.healthScore !== b.item.healthScore) {
    return (b.item.healthScore as number) - (a.item.healthScore as number)
  }

  const hasLatA =
    typeof a.item.latencyMs === 'number' && Number.isFinite(a.item.latencyMs) && a.item.latencyMs >= 0
  const hasLatB =
    typeof b.item.latencyMs === 'number' && Number.isFinite(b.item.latencyMs) && b.item.latencyMs >= 0
  if (hasLatA !== hasLatB) return hasLatA ? -1 : 1
  if (hasLatA && hasLatB && a.item.latencyMs !== b.item.latencyMs) {
    return (a.item.latencyMs as number) - (b.item.latencyMs as number)
  }

  return a.order - b.order
}

function nonBlank(value: string | null | undefined): string | null {
  if (typeof value !== 'string') return null
  return value.trim().length > 0 ? value : null
}

function mergeCandidateMetadata<T extends SearchResultLike>(winner: T, other: T): T {
  const coverUrl = nonBlank(winner.coverUrl) ?? nonBlank(other.coverUrl)
  const intro = nonBlank(winner.intro) ?? nonBlank(other.intro)
  const latestChapter = nonBlank(winner.latestChapter) ?? nonBlank(other.latestChapter)
  const author = cleanAuthorDisplay(winner.author)
    ? winner.author
    : cleanAuthorDisplay(other.author)
      ? other.author
      : winner.author
  if (
    coverUrl === (winner.coverUrl ?? null) &&
    intro === (winner.intro ?? null) &&
    latestChapter === (winner.latestChapter ?? null) &&
    author === winner.author
  ) {
    return winner
  }
  return { ...winner, author, coverUrl, intro, latestChapter }
}

/**
 * Groups search hits by normalized (title, author) using NFKC, conservative author prefix/suffix
 * cleanup, whitespace collapsing, and case-insensitive matching. Deduplicates identical
 * (sourceId, bookUrl) entries and ranks sources by healthScore desc, latencyMs asc, then order.
 */
export function aggregateSearchResults<T extends SearchResultLike>(
  items: ReadonlyArray<T>,
  query?: string | null,
): AggregatedSearchGroup<T>[] {
  if (items.length === 0) return []

  const groupOrder: string[] = []
  const groupBuckets = new Map<string, Map<string, { item: T; order: number }>>()

  for (let i = 0; i < items.length; i += 1) {
    const item = items[i]
    if (!item) continue
    const normTitle = normalizeBookIdentityPart(item.name)
    const normAuthor = normalizeBookIdentityPart(cleanAuthorDisplay(item.author))
    const groupKey = normTitle ? JSON.stringify([normTitle, normAuthor]) : `item:${item.key}`

    let bucket = groupBuckets.get(groupKey)
    if (!bucket) {
      bucket = new Map()
      groupBuckets.set(groupKey, bucket)
      groupOrder.push(groupKey)
    }

    const trimmedBookUrl = typeof item.bookUrl === 'string' ? item.bookUrl.trim() : ''
    const hasSourceBookPair =
      typeof item.sourceId === 'number' && Number.isFinite(item.sourceId) && trimmedBookUrl.length > 0
    const dedupKey = hasSourceBookPair
      ? `src:${item.sourceId}\u0000${trimmedBookUrl}`
      : `key:${item.key}`

    const incoming = { item, order: i }
    const existing = bucket.get(dedupKey)
    if (!existing) {
      bucket.set(dedupKey, incoming)
    } else if (compareSearchCandidates(incoming, existing) < 0) {
      bucket.set(dedupKey, {
        item: mergeCandidateMetadata(incoming.item, existing.item),
        order: existing.order,
      })
    } else {
      bucket.set(dedupKey, {
        item: mergeCandidateMetadata(existing.item, incoming.item),
        order: existing.order,
      })
    }
  }

  const groups: AggregatedSearchGroup<T>[] = groupOrder.map((groupKey) => {
    const entries = [...(groupBuckets.get(groupKey)?.values() ?? [])]
    entries.sort(compareSearchCandidates)
    const sorted = entries.map((e) => e.item)
    const primary = sorted[0]!
    const alternates = sorted.slice(1)
    const author =
      cleanAuthorDisplay(primary.author) ||
      sorted.map((entry) => cleanAuthorDisplay(entry.author)).find((val) => val.length > 0) ||
      ''
    const coverUrl =
      nonBlank(primary.coverUrl) ??
      sorted.find((entry) => nonBlank(entry.coverUrl))?.coverUrl ??
      null
    const intro =
      nonBlank(primary.intro) ?? sorted.find((entry) => nonBlank(entry.intro))?.intro ?? null
    const latestChapter =
      nonBlank(primary.latestChapter) ??
      sorted.find((entry) => nonBlank(entry.latestChapter))?.latestChapter ??
      null

    return {
      key: groupKey,
      name: primary.name,
      author,
      coverUrl,
      intro,
      latestChapter,
      primary,
      alternates,
      sourceCount: sorted.length,
    }
  })

  return query ? sortAggregatedSearchGroups(groups, query) : groups
}

export const SEARCH_MAX_AUTO_BATCHES = 5
export const SEARCH_AUTO_TIME_BUDGET_MS = 10_000

const WRAPPING_TITLE_BRACKETS: ReadonlyArray<readonly [string, string]> = [
  ['《', '》'],
  ['「', '」'],
  ['【', '】'],
  ['『', '』'],
]

function hasWrappingBracketPair(value: string, open: string, close: string): boolean {
  if (!value.startsWith(open) || !value.endsWith(close) || value.length <= open.length + close.length) {
    return false
  }
  let depth = 0
  for (let i = 0; i < value.length; i += 1) {
    const ch = value[i]
    if (ch === open) depth += 1
    else if (ch === close) depth -= 1
    if (depth === 0 && i < value.length - 1) {
      return false
    }
  }
  return depth === 0
}

/**
 * Normalizes a book title or search query for exact/prefix/substring matching:
 * NFKC normalization, control/zero-width stripping, whitespace collapsing,
 * lowercasing, and conservative stripping of wrapping title brackets
 * (《》/「」/【】/『』). Subtitles and suffixes remain intact so fanfics are not
 * misclassified as exact title hits.
 */
export function normalizeSearchTitle(value: string | null | undefined): string {
  let normalized = normalizeBookIdentityPart(value)
  while (normalized.length > 0) {
    let stripped = false
    for (const [open, close] of WRAPPING_TITLE_BRACKETS) {
      if (hasWrappingBracketPair(normalized, open, close)) {
        const inner = normalized.slice(open.length, normalized.length - close.length).trim()
        if (inner.length > 0) {
          normalized = inner
          stripped = true
          break
        }
      }
    }
    if (!stripped) break
  }
  return normalized
}

/**
 * Ranks how closely a book title matches a search query (lower is better):
 * 0 = exact normalized title match
 * 1 = normalized title starts with normalized query
 * 2 = normalized title includes normalized query
 * 3 = other (or blank title/query)
 */
export function titleMatchRank(
  bookName: string | null | undefined,
  query: string | null | undefined,
): number {
  const normQuery = normalizeSearchTitle(query)
  const normTitle = normalizeSearchTitle(bookName)
  if (!normQuery || !normTitle) return 3
  if (normTitle === normQuery) return 0
  if (normTitle.startsWith(normQuery)) return 1
  if (normTitle.includes(normQuery)) return 2
  return 3
}

/**
 * True only when the normalized book title (never author) matches the normalized query verbatim.
 */
export function isExactTitleMatch(
  bookName: string | null | undefined,
  query: string | null | undefined,
): boolean {
  return titleMatchRank(bookName, query) === 0
}

/**
 * Counts entries whose title (never author) is an exact normalized match for query.
 * Works for both raw search result items and aggregated title+author groups.
 */
export function countExactTitleMatches(
  items: ReadonlyArray<{ name: string }>,
  query: string | null | undefined,
): number {
  if (!normalizeSearchTitle(query) || items.length === 0) return 0
  let count = 0
  for (const item of items) {
    if (titleMatchRank(item.name, query) === 0) {
      count += 1
    }
  }
  return count
}

/**
 * Returns a new array of flat search results sorted by titleMatchRank ascending,
 * then existing candidate ordering (healthScore desc, latencyMs asc, original order).
 */
export function sortSearchResults<T extends SearchResultLike>(
  items: ReadonlyArray<T>,
  query?: string | null,
): T[] {
  if (items.length <= 1 || !normalizeSearchTitle(query)) {
    return [...items]
  }
  return items
    .map((item, order) => ({
      item,
      order,
      rank: titleMatchRank(item.name, query),
    }))
    .sort((a, b) => a.rank - b.rank || compareSearchCandidates(a, b))
    .map((entry) => entry.item)
}

/**
 * Returns a new array of aggregated search groups sorted by titleMatchRank ascending,
 * then sourceCount descending, then primary candidate ordering (healthScore desc,
 * latencyMs asc, original order).
 */
export function sortAggregatedSearchGroups<T extends SearchResultLike>(
  groups: ReadonlyArray<AggregatedSearchGroup<T>>,
  query?: string | null,
): AggregatedSearchGroup<T>[] {
  if (groups.length <= 1 || !normalizeSearchTitle(query)) {
    return [...groups]
  }
  return groups
    .map((group, order) => ({
      group,
      order,
      rank: titleMatchRank(group.name, query),
    }))
    .sort(
      (a, b) =>
        a.rank - b.rank ||
        b.group.sourceCount - a.group.sourceCount ||
        compareSearchCandidates(
          { item: a.group.primary, order: a.order },
          { item: b.group.primary, order: b.order },
        ),
    )
    .map((entry) => entry.group)
}

export interface AutoContinueSearchDecisionInput {
  query: string
  exactMatchCount: number
  hasMore: boolean
  nextOffset: number | null
  batchesCompleted: number
  maxAutoBatches?: number
  elapsedMs: number
  softTimeBudgetMs?: number
  cancelled: boolean
  hadError?: boolean
  previousOffset?: number | null
}

/**
 * Decides whether a fresh search (offset=0) should automatically continue scanning
 * the next batch because zero exact title hits have appeared so far.
 * `batchesCompleted` includes the initial batch (default cap: 5 batches total = 1 + 4 extra).
 */
export function shouldAutoContinueSearch(input: AutoContinueSearchDecisionInput): boolean {
  if (input.cancelled || input.hadError) return false
  if (!normalizeSearchTitle(input.query)) return false
  if (input.exactMatchCount > 0) return false
  if (!input.hasMore) return false
  if (
    typeof input.nextOffset !== 'number' ||
    !Number.isFinite(input.nextOffset) ||
    input.nextOffset < 0
  ) {
    return false
  }
  if (
    typeof input.previousOffset === 'number' &&
    Number.isFinite(input.previousOffset) &&
    input.nextOffset <= input.previousOffset
  ) {
    return false
  }
  const maxBatches = input.maxAutoBatches ?? SEARCH_MAX_AUTO_BATCHES
  if (!Number.isFinite(maxBatches) || maxBatches <= 1 || input.batchesCompleted >= maxBatches) {
    return false
  }
  const budgetMs = input.softTimeBudgetMs ?? SEARCH_AUTO_TIME_BUDGET_MS
  if (!Number.isFinite(budgetMs) || input.elapsedMs >= budgetMs) {
    return false
  }
  return true
}

export interface RecoveryProbeRequestPayload {
  scope: 'PUBLIC' | 'PRIVATE'
  recoveryOnly: true
  keyword?: string
}

/**
 * Builds the request payload for a recovery-only full-pool probe targeting auto-disabled sources.
 */
export function buildRecoveryProbeRequest(
  scope: 'PUBLIC' | 'PRIVATE',
  keyword?: string | null,
): RecoveryProbeRequestPayload {
  const trimmed = (keyword ?? '').trim().slice(0, 32)
  return trimmed ? { scope, recoveryOnly: true, keyword: trimmed } : { scope, recoveryOnly: true }
}

export interface ProbeJobProgressInput {
  running?: boolean
  cancelled?: boolean
  total: number
  processed: number
  ok?: number
  empty?: number
  timeout?: number
  ssrfBlocked?: number
  error?: number
  autoDisabledCount?: number
  errorMessage?: string | null
}

export interface ProbeJobProgressOutput {
  pct: number
  summaryText: string
}

export interface FormatProbeJobProgressOptions {
  recoveryOnly?: boolean
}

/**
 * Formats progress percentage and summary copy for a background full-pool or recovery-only probe job.
 * Safely guards total = 0 and invalid numeric fields.
 */
export function formatProbeJobProgress(
  status: ProbeJobProgressInput | null | undefined,
  options?: FormatProbeJobProgressOptions,
): ProbeJobProgressOutput {
  const isRecovery = options?.recoveryOnly === true
  if (!status) {
    return { pct: 0, summaryText: isRecovery ? '暂无回血复测任务' : '暂无体检任务' }
  }
  const total = nonNegInt(status.total)
  const rawProcessed = nonNegInt(status.processed)
  const processed = total > 0 ? Math.min(total, rawProcessed) : rawProcessed
  const pct = total > 0 ? Math.max(0, Math.min(100, Math.round((processed / total) * 100))) : 0
  const ok = nonNegInt(status.ok ?? 0)
  const empty = nonNegInt(status.empty ?? 0)
  const timeout = nonNegInt(status.timeout ?? 0)
  const ssrf = nonNegInt(status.ssrfBlocked ?? 0)
  const error = nonNegInt(status.error ?? 0)
  const autoDisabled = nonNegInt(status.autoDisabledCount ?? 0)
  const cleanErr = (status.errorMessage ?? '').replace(/[\u0000-\u001f\u007f]/g, '').trim()

  if (isRecovery) {
    const recoveryCounts = `已恢复 ${ok} · 空结果 ${empty} · 超时 ${timeout} · SSRF ${ssrf} · 失败 ${error}`
    if (status.running) {
      const prefix = status.cancelled ? '停止中' : '回血复测中'
      return {
        pct,
        summaryText: `${prefix}（${processed}/${total}，${pct}%） · ${recoveryCounts}`,
      }
    }
    if (status.cancelled) {
      return {
        pct,
        summaryText: `回血复测已停止：检查 ${processed}/${total} 个自动停用源，恢复 ${ok} 个`,
      }
    }
    if (cleanErr) {
      return {
        pct,
        summaryText: `回血复测异常（${processed}/${total}，${pct}%）：${cleanErr} · 已恢复 ${ok} 个`,
      }
    }
    return {
      pct,
      summaryText: `回血复测完成：检查 ${processed} 个自动停用源，恢复 ${ok} 个`,
    }
  }

  const counts = `正常 ${ok} · 空结果 ${empty} · 超时 ${timeout} · SSRF ${ssrf} · 失败 ${error} · 已自动停用 ${autoDisabled}`

  if (status.running) {
    const prefix = status.cancelled ? '停止中' : '体检中'
    return {
      pct,
      summaryText: `${prefix}（${processed}/${total}，${pct}%） · ${counts}`,
    }
  }
  if (status.cancelled) {
    return {
      pct,
      summaryText: `已停止（${processed}/${total}，${pct}%） · ${counts}`,
    }
  }
  if (cleanErr) {
    return {
      pct,
      summaryText: `体检异常（${processed}/${total}，${pct}%）：${cleanErr} · ${counts}`,
    }
  }
  return {
    pct,
    summaryText: `体检完成（${processed}/${total}，${pct}%） · ${counts}`,
  }
}

export const PASSWORD_MIN_LENGTH = 8
export const PASSWORD_MAX_LENGTH = 128

/**
 * Validates inputs for changing the signed-in user's password.
 * Returns a crisp Chinese error message, or null when valid.
 */
export function validateChangePassword(
  currentPassword: string,
  newPassword: string,
  confirmPassword: string,
): string | null {
  if (!currentPassword) {
    return '请输入当前密码'
  }
  if (newPassword.length < PASSWORD_MIN_LENGTH) {
    return `新密码长度至少为 ${PASSWORD_MIN_LENGTH} 位`
  }
  if (newPassword.length > PASSWORD_MAX_LENGTH) {
    return `新密码长度不能超过 ${PASSWORD_MAX_LENGTH} 位`
  }
  if (newPassword === currentPassword) {
    return '新密码不能与当前密码相同'
  }
  if (confirmPassword !== newPassword) {
    return '两次输入的新密码不一致'
  }
  return null
}

/**
 * Normalizes a Vue Router search query parameter (`?q=...`) into a trimmed single string.
 * Handles string, array (first non-blank string entry), and non-string values safely.
 */
export function normalizeRouteSearchQuery(raw: unknown): string {
  if (typeof raw === 'string') {
    return raw.replace(/[\u0000-\u001f\u007f]/g, '').trim()
  }
  if (Array.isArray(raw)) {
    for (const entry of raw) {
      if (typeof entry === 'string') {
        const cleaned = entry.replace(/[\u0000-\u001f\u007f]/g, '').trim()
        if (cleaned) return cleaned
      }
    }
  }
  return ''
}

/**
 * Maps raw API source scope codes (`PUBLIC` / `PRIVATE`) to reader-friendly Chinese labels.
 */
export function formatSourceScopeLabel(scope?: string | null): string {
  if (typeof scope !== 'string') return ''
  const normalized = scope.trim().toUpperCase()
  if (normalized === 'PUBLIC') return '公共源'
  if (normalized === 'PRIVATE') return '私有源'
  return scope.trim()
}
