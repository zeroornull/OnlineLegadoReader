import type { BookmarkDto, HighlightColor, HighlightDto } from '../api/types.ts'

export const HIGHLIGHT_COLORS: readonly HighlightColor[] = [
  'amber',
  'green',
  'blue',
  'pink',
  'purple',
]

export const HIGHLIGHT_COLOR_LABELS: Record<HighlightColor, string> = {
  amber: '琥珀',
  green: '翠绿',
  blue: '晴蓝',
  pink: '樱粉',
  purple: '暮紫',
}

export function isValidHighlightColor(value: unknown): value is HighlightColor {
  return (
    typeof value === 'string' &&
    (HIGHLIGHT_COLORS as readonly string[]).includes(value)
  )
}

export function normalizeHighlightColor(
  value: unknown,
  fallback: HighlightColor = 'amber',
): HighlightColor {
  return isValidHighlightColor(value) ? value : fallback
}

const WINDOWS_RESERVED_RE = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?$/i
const FORBIDDEN_FILENAME_CHARS_RE = /[<>:"/\\|?*]/g
const CONTROL_CHARS_RE = /[\u0000-\u001f\u007f-\u009f]/g

/**
 * Sanitizes an exported annotation filename against path separators, traversal dots,
 * control characters, and reserved device names across OSes.
 */
export function sanitizeExportFilename(
  rawTitle: string,
  ext: 'md' | 'txt' | 'epub',
  fallbackBase = 'book-annotations',
): string {
  const safeExt = ext === 'txt' || ext === 'epub' ? ext : 'md'
  let cleaned = (rawTitle ?? '')
    .replace(CONTROL_CHARS_RE, '')
    .replace(FORBIDDEN_FILENAME_CHARS_RE, '_')
    .replace(/\.{2,}/g, '_')
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/^[.\s_-]+|[.\s_-]+$/g, '')

  if (cleaned.length > 80) {
    cleaned = cleaned.slice(0, 80).trim().replace(/[.\s_-]+$/g, '')
  }

  if (!cleaned) {
    cleaned = fallbackBase
  } else if (WINDOWS_RESERVED_RE.test(cleaned)) {
    cleaned = `_${cleaned}`
  }

  return `${cleaned}.${safeExt}`
}

export interface ExportAnnotationsInput {
  bookTitle: string
  author?: string | null
  bookmarks: ReadonlyArray<BookmarkDto>
  highlights: ReadonlyArray<HighlightDto>
  chapterTitles?: Readonly<Record<number, string>>
  exportedAt?: number
}

function cleanPlainText(raw: string | null | undefined): string {
  if (!raw) return ''
  return raw
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    .replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, '')
    .trim()
}

function formatExportTimestamp(timestampMs: number): string {
  if (!timestampMs || !Number.isFinite(timestampMs)) return '未知时间'
  const date = new Date(timestampMs)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function groupByChapter(input: ExportAnnotationsInput): Array<{
  chapterIdx: number
  title: string
  bookmarks: BookmarkDto[]
  highlights: HighlightDto[]
}> {
  const map = new Map<
    number,
    { bookmarks: BookmarkDto[]; highlights: HighlightDto[] }
  >()

  for (const bm of input.bookmarks) {
    const idx = Number.isFinite(bm.chapterIdx) ? Math.max(0, Math.trunc(bm.chapterIdx)) : 0
    const bucket = map.get(idx) ?? { bookmarks: [], highlights: [] }
    bucket.bookmarks.push(bm)
    map.set(idx, bucket)
  }

  for (const hl of input.highlights) {
    const idx = Number.isFinite(hl.chapterIdx) ? Math.max(0, Math.trunc(hl.chapterIdx)) : 0
    const bucket = map.get(idx) ?? { bookmarks: [], highlights: [] }
    bucket.highlights.push(hl)
    map.set(idx, bucket)
  }

  const chapterIndices = Array.from(map.keys()).sort((a, b) => a - b)
  return chapterIndices.map((chapterIdx) => {
    const bucket = map.get(chapterIdx)!
    bucket.bookmarks.sort((a, b) => a.createdAt - b.createdAt || a.id - b.id)
    bucket.highlights.sort((a, b) => a.createdAt - b.createdAt || a.id - b.id)
    const rawTitle = cleanPlainText(input.chapterTitles?.[chapterIdx])
    return {
      chapterIdx,
      title: rawTitle || `第 ${chapterIdx + 1} 章`,
      bookmarks: bucket.bookmarks,
      highlights: bucket.highlights,
    }
  })
}

function prefixLines(text: string, prefix: string): string {
  return text
    .split('\n')
    .map((line) => `${prefix}${line}`)
    .join('\n')
}

/**
 * Formats bookmarks, highlights, and notes strictly into plain Markdown (zero HTML generation).
 */
export function exportAnnotationsToMarkdown(input: ExportAnnotationsInput): string {
  const bookTitle = cleanPlainText(input.bookTitle) || '未命名书籍'
  const author = cleanPlainText(input.author)
  const exportedAt = formatExportTimestamp(input.exportedAt ?? Date.now())
  const lines: string[] = [
    `# ${bookTitle} — 书签与高亮笔记`,
    '',
  ]
  if (author) {
    lines.push(`- 作者：${author}`)
  }
  lines.push(`- 导出时间：${exportedAt}`)
  lines.push(`- 书签数：${input.bookmarks.length} · 高亮数：${input.highlights.length}`)
  lines.push('')

  const groups = groupByChapter(input)
  if (groups.length === 0) {
    lines.push('暂无书签与高亮记录。')
    return `${lines.join('\n')}\n`
  }

  lines.push('---', '')

  for (const group of groups) {
    lines.push(`## ${group.title}`, '')

    if (group.bookmarks.length > 0) {
      lines.push('### 书签', '')
      for (const bm of group.bookmarks) {
        const ts = formatExportTimestamp(bm.createdAt)
        const loc = cleanPlainText(bm.locator)
        lines.push(`- **书签**${loc ? ` · \`${loc}\`` : ''} · ${ts}`)
        const excerpt = cleanPlainText(bm.excerpt)
        if (excerpt) {
          lines.push(prefixLines(excerpt, '  > '))
        }
        const note = cleanPlainText(bm.note)
        if (note) {
          lines.push(`  - 备注：${note.replace(/\n/g, '\n    ')}`)
        }
      }
      lines.push('')
    }

    if (group.highlights.length > 0) {
      lines.push('### 高亮与笔记', '')
      for (const hl of group.highlights) {
        const color = normalizeHighlightColor(hl.color)
        const colorLabel = HIGHLIGHT_COLOR_LABELS[color]
        const ts = formatExportTimestamp(hl.createdAt)
        const loc = cleanPlainText(hl.startLocator)
        lines.push(`- **[${colorLabel}]**${loc ? ` · \`${loc}\`` : ''} · ${ts}`)
        const excerpt = cleanPlainText(hl.excerpt)
        if (excerpt) {
          lines.push(prefixLines(excerpt, '  > '))
        }
        const note = cleanPlainText(hl.note)
        if (note) {
          lines.push(`  - 笔记：${note.replace(/\n/g, '\n    ')}`)
        }
      }
      lines.push('')
    }
  }

  return `${lines.join('\n').trimEnd()}\n`
}

/**
 * Formats bookmarks, highlights, and notes strictly into plain TXT (zero HTML generation).
 */
export function exportAnnotationsToTxt(input: ExportAnnotationsInput): string {
  const bookTitle = cleanPlainText(input.bookTitle) || '未命名书籍'
  const author = cleanPlainText(input.author)
  const exportedAt = formatExportTimestamp(input.exportedAt ?? Date.now())
  const lines: string[] = [
    `${bookTitle} — 书签与高亮笔记`,
    '========================================',
  ]
  if (author) {
    lines.push(`作者：${author}`)
  }
  lines.push(`导出时间：${exportedAt}`)
  lines.push(`书签数：${input.bookmarks.length} | 高亮数：${input.highlights.length}`)
  lines.push('')

  const groups = groupByChapter(input)
  if (groups.length === 0) {
    lines.push('暂无书签与高亮记录。')
    return `${lines.join('\n')}\n`
  }

  for (const group of groups) {
    lines.push(`[${group.title}]`)
    lines.push('----------------------------------------')

    for (const bm of group.bookmarks) {
      const ts = formatExportTimestamp(bm.createdAt)
      lines.push(`书签 (${ts})`)
      const excerpt = cleanPlainText(bm.excerpt)
      if (excerpt) lines.push(prefixLines(excerpt, '  '))
      const note = cleanPlainText(bm.note)
      if (note) lines.push(prefixLines(note, '  备注：'))
      lines.push('')
    }

    for (const hl of group.highlights) {
      const color = normalizeHighlightColor(hl.color)
      const colorLabel = HIGHLIGHT_COLOR_LABELS[color]
      const ts = formatExportTimestamp(hl.createdAt)
      lines.push(`高亮 [${colorLabel}] (${ts})`)
      const excerpt = cleanPlainText(hl.excerpt)
      if (excerpt) lines.push(prefixLines(excerpt, '  '))
      const note = cleanPlainText(hl.note)
      if (note) lines.push(prefixLines(note, '  笔记：'))
      lines.push('')
    }
  }

  return `${lines.join('\n').trimEnd()}\n`
}

/**
 * Triggers a safe client-side Blob download for generated Markdown or TXT content.
 */
export function downloadAnnotationsFile(
  content: string,
  bookTitle: string,
  ext: 'md' | 'txt',
): string {
  const filename = sanitizeExportFilename(bookTitle, ext)
  if (typeof document === 'undefined' || typeof URL === 'undefined') {
    return filename
  }
  const mime = ext === 'md' ? 'text/markdown;charset=utf-8' : 'text/plain;charset=utf-8'
  const blob = new Blob([content], { type: mime })
  const objectUrl = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = objectUrl
  link.download = filename
  link.rel = 'noopener'
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
  return filename
}
