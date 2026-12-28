import assert from 'node:assert/strict'
import test from 'node:test'
import { SseParser } from '../src/api/sse.ts'
import {
  buildChapterCacheKey,
  chapterCache,
  isCacheKeyForScopedBook,
  selectEvictionKeys,
} from '../src/services/chapterCache.ts'
import { CoverBlobCache } from '../src/services/coverCache.ts'
import {
  CUSTOM_FONT_MAX_BYTES,
  detectFontFormat,
  formatFontFormatLabel,
  sanitizeFontFileName,
  validateCustomFontBytes,
} from '../src/services/customFontStore.ts'
import {
  FONT_FAMILY_CSS,
  isValidReaderFontFamily,
  normalizeReaderFontFamily,
  READER_FONT_IDS,
  READER_FONT_OPTIONS,
} from '../src/utils/readerFonts.ts'
import {
  exportAnnotationsToMarkdown,
  exportAnnotationsToTxt,
  HIGHLIGHT_COLORS,
  isValidHighlightColor,
  normalizeHighlightColor,
  sanitizeExportFilename,
} from '../src/utils/exportAnnotations.ts'
import {
  aggregateSearchResults,
  buildLocalBookDownloadName,
  buildRecoveryProbeRequest,
  buildSwitchedReaderQuery,
  clampDebugPage,
  clampExportChapters,
  cleanAuthorDisplay,
  computeCacheRangePreview,
  countExactTitleMatches,
  EXPORT_CHAPTER_PRESETS,
  EXPORT_MAX_CHAPTERS,
  formatArchiveSummary,
  formatCacheProgressText,
  formatCacheSpeedEta,
  formatCharCount,
  formatCooldownHint,
  formatFallbackBadge,
  formatHitRate,
  formatNextSyncLabel,
  formatPct,
  formatProbeJobProgress,
  formatReadingDuration,
  formatSize,
  formatSourceScopeLabel,
  getProbeStatusMeta,
  isExactTitleMatch,
  matchesProbeFilter,
  normalizeRouteSearchQuery,
  normalizeSearchTitle,
  parseSourceImportJson,
  PASSWORD_MAX_LENGTH,
  PASSWORD_MIN_LENGTH,
  sanitizeImageUrl,
  SEARCH_AUTO_TIME_BUDGET_MS,
  SEARCH_MAX_AUTO_BATCHES,
  shouldAutoContinueSearch,
  sortAggregatedSearchGroups,
  sortSearchResults,
  splitParagraphs,
  stripLeadingDuplicateHeading,
  titleMatchRank,
  validateChangePassword,
} from '../src/utils/format.ts'
import {
  computeEpubMargin,
  computePagedInnerWidth,
  DARK_APP_THEME_COLOR,
  detectSwipeDirection,
  LIGHT_APP_THEME_COLOR,
  resolveThemeColor,
  shouldShowMobileBottomNav,
} from '../src/utils/mobile.ts'
import { computeScrollTopForIndex, computeVirtualWindow } from '../src/utils/virtualList.ts'

test('SseParser parses chunked multi-line events, CRLF, and comments', () => {
  const parser = new SseParser()
  const a = parser.push(': keep-alive\r\nevent: status\r\ndata: {"activeSources":3}\r\n')
  assert.equal(a.length, 0)
  const b = parser.push('\r\nevent: result\ndata: line1\ndata: line2\nid: 7\n\n')
  assert.equal(b.length, 2)
  assert.deepEqual(b[0], { event: 'status', data: '{"activeSources":3}', id: undefined })
  assert.deepEqual(b[1], { event: 'result', data: 'line1\nline2', id: '7' })
  const tail = parser.push('event: done\ndata: {"resultCount":1}')
  assert.equal(tail.length, 0)
  const flushed = parser.finish()
  assert.deepEqual(flushed, [{ event: 'done', data: '{"resultCount":1}', id: '7' }])
})

test('computeVirtualWindow bounds DOM slice for 10,000 chapters', () => {
  const win = computeVirtualWindow({
    totalCount: 10000,
    itemHeight: 44,
    viewportHeight: 440,
    scrollTop: 44 * 5000,
    overscan: 5,
  })
  assert.equal(win.totalHeight, 440000)
  assert.equal(win.startIndex, 4995)
  assert.equal(win.endIndex, 5016)
  assert.equal(win.offsetTop, 4995 * 44)
  assert.ok(win.endIndex - win.startIndex < 30)

  const scrollTarget = computeScrollTopForIndex({
    targetIndex: 5000,
    totalCount: 10000,
    itemHeight: 44,
    viewportHeight: 440,
  })
  assert.equal(scrollTarget, 5000 * 44 - 198)
})

test('selectEvictionKeys evicts oldest entries by updatedAt', () => {
  const entries = [
    { cacheKey: buildChapterCacheKey(1, 'LOCAL_TXT:1', 0), updatedAt: 100 },
    { cacheKey: buildChapterCacheKey(1, 'LOCAL_TXT:1', 1), updatedAt: 50 },
    { cacheKey: buildChapterCacheKey(1, 'LOCAL_TXT:1', 2), updatedAt: 300 },
    { cacheKey: buildChapterCacheKey(1, 'LOCAL_TXT:1', 3), updatedAt: 200 },
  ]
  const evict = selectEvictionKeys(entries, 2)
  assert.deepEqual(evict, ['u:1::LOCAL_TXT:1::1', 'u:1::LOCAL_TXT:1::0'])
  assert.deepEqual(selectEvictionKeys(entries, 10), [])
})

test('chapterCache namespaces keys and isolates entries per userId', async () => {
  await chapterCache.clear()
  assert.equal(buildChapterCacheKey(1, 'ONLINE:42', 3), 'u:1::ONLINE:42::3')
  assert.equal(buildChapterCacheKey(2, 'ONLINE:42', 3), 'u:2::ONLINE:42::3')
  assert.notEqual(
    buildChapterCacheKey(1, 'ONLINE:42', 3),
    buildChapterCacheKey(2, 'ONLINE:42', 3),
  )

  await chapterCache.put(1, 'LOCAL_TXT:7', 0, 'User 1 Ch 1', 'Alpha')
  await chapterCache.put(2, 'LOCAL_TXT:7', 0, 'User 2 Ch 1', 'Beta')

  const u1 = await chapterCache.get(1, 'LOCAL_TXT:7', 0)
  const u2 = await chapterCache.get(2, 'LOCAL_TXT:7', 0)
  const u3 = await chapterCache.get(3, 'LOCAL_TXT:7', 0)
  assert.equal(u1?.title, 'User 1 Ch 1')
  assert.deepEqual(u1?.paragraphs, ['Alpha'])
  assert.equal(u2?.title, 'User 2 Ch 1')
  assert.deepEqual(u2?.paragraphs, ['Beta'])
  assert.equal(u3, null)
  assert.equal(await chapterCache.has(1, 'LOCAL_TXT:7', 0), true)
  assert.equal(await chapterCache.has(3, 'LOCAL_TXT:7', 0), false)

  // Deleting a book for user 1 must not delete user 2's entry with the same bookKey
  await chapterCache.deleteBook(1, 'LOCAL_TXT:7')
  assert.equal(await chapterCache.get(1, 'LOCAL_TXT:7', 0), null)
  assert.equal((await chapterCache.get(2, 'LOCAL_TXT:7', 0))?.title, 'User 2 Ch 1')

  await chapterCache.clear()
  assert.equal(await chapterCache.get(2, 'LOCAL_TXT:7', 0), null)
})

test('splitParagraphs outputs plain text lines without HTML execution', () => {
  const raw = '  \u3000第一段\r\n\r\n<script>alert(1)</script>\n   第二段  '
  const paras = splitParagraphs(raw)
  assert.deepEqual(paras, ['第一段', '<script>alert(1)</script>', '第二段'])
})

test('sanitizeImageUrl allows http/https and relative paths only', () => {
  assert.equal(sanitizeImageUrl('https://example.com/cover.jpg'), 'https://example.com/cover.jpg')
  assert.equal(sanitizeImageUrl('/api/local-books/1/cover'), '/api/local-books/1/cover')
  assert.equal(sanitizeImageUrl('//evil.example/x.png'), null)
  assert.equal(sanitizeImageUrl('javascript:alert(1)'), null)
  assert.equal(sanitizeImageUrl('data:text/html,<svg onload=alert(1)>'), null)
})

test('parseSourceImportJson accepts single object and array with validation', () => {
  const single = parseSourceImportJson(
    JSON.stringify({
      bookSourceName: 'Test Source',
      bookSourceUrl: 'https://source.example.com',
      bookSourceGroup: 'Demo',
    }),
  )
  assert.equal(single.length, 1)
  assert.equal(single[0]?.name, 'Test Source')
  assert.equal(single[0]?.groupName, 'Demo')
  assert.equal(single[0]?.enabled, true)

  const arr = parseSourceImportJson(
    JSON.stringify([
      { name: 'A', sourceUrl: 'http://a.example.com', enabled: false },
      { bookSourceName: 'B', bookSourceUrl: 'https://b.example.com' },
    ]),
  )
  assert.equal(arr.length, 2)
  assert.equal(arr[0]?.enabled, false)

  assert.throws(() => parseSourceImportJson('[{"bookSourceName":"Bad","bookSourceUrl":"ftp://bad"}]'))
  assert.throws(() => parseSourceImportJson('[]'))
})

test('format helpers format sizes and percentages safely', () => {
  assert.equal(formatSize(0), '0 B')
  assert.equal(formatSize(2048), '2.0 KB')
  assert.equal(formatSize(5 * 1024 * 1024), '5.00 MB')
  assert.equal(formatPct(125), '100.0%')
  assert.equal(formatPct(-4), '0.0%')
  assert.equal(formatPct(33.34), '33.3%')
  assert.equal(formatHitRate(0.856, 0, 0), '85.6%')
  assert.equal(formatHitRate(72.4, 0, 0), '72.4%')
  assert.equal(formatHitRate(undefined, 3, 1), '75.0%')
  assert.equal(formatHitRate(undefined, 0, 0), '—')
})

test('stripLeadingDuplicateHeading removes matching first non-empty paragraph', () => {
  assert.deepEqual(
    stripLeadingDuplicateHeading('第一章 初入江湖', ['  第一章\u3000初入江湖  ', '夜雨微凉。', '灯火初上。']),
    ['夜雨微凉。', '灯火初上。'],
  )
  assert.deepEqual(
    stripLeadingDuplicateHeading('第一章 初入江湖', ['', '第一章  初入江湖', '正文内容']),
    ['正文内容'],
  )
  assert.deepEqual(
    stripLeadingDuplicateHeading('第一章 初入江湖', ['正文开头', '第一章 初入江湖']),
    ['正文开头', '第一章 初入江湖'],
  )
  assert.deepEqual(stripLeadingDuplicateHeading('', ['第一章', '正文']), ['第一章', '正文'])
})

test('CoverBlobCache deduplicates concurrent fetches, isolates users, and revokes on clear', async () => {
  const cache = new CoverBlobCache()
  let fetches = 0
  let seq = 0
  const revoked: string[] = []
  const makeUrl = () => `blob:cover-${++seq}`
  const revokeUrl = (u: string) => {
    revoked.push(u)
  }
  const delayedBlob = () =>
    new Promise<Blob>((resolve) => {
      fetches += 1
      setTimeout(() => resolve(new Blob(['img'])), 15)
    })

  // Concurrent requests for the same (userId, bookId) share one fetch
  const [u1a, u1b] = await Promise.all([
    cache.getOrFetch(1, 42, delayedBlob, makeUrl, revokeUrl),
    cache.getOrFetch(1, 42, delayedBlob, makeUrl, revokeUrl),
  ])
  assert.equal(fetches, 1)
  assert.equal(u1a, u1b)

  // Repeat read hits memory cache without fetching
  const u1c = await cache.getOrFetch(1, 42, delayedBlob, makeUrl, revokeUrl)
  assert.equal(fetches, 1)
  assert.equal(u1c, u1a)

  // Different userId with same bookId gets isolated entry
  const u2 = await cache.getOrFetch(2, 42, delayedBlob, makeUrl, revokeUrl)
  assert.equal(fetches, 2)
  assert.notEqual(u2, u1a)

  // Clear revokes all object URLs and empties cache
  cache.clear(revokeUrl)
  assert.equal(cache.size(), 0)
  assert.equal(revoked.length, 2)
  assert.ok(revoked.includes(u1a!))
  assert.ok(revoked.includes(u2!))

  // In-flight fetch completing after clear immediately revokes its blob URL and does not repopulate cache
  let resolveSlow!: (b: Blob) => void
  const slowPromise = cache.getOrFetch(
    1,
    99,
    () =>
      new Promise<Blob>((resolve) => {
        resolveSlow = resolve
      }),
    makeUrl,
    revokeUrl,
  )
  cache.clear(revokeUrl)
  resolveSlow(new Blob(['stale']))
  const staleResult = await slowPromise
  assert.equal(staleResult, null)
  assert.equal(cache.size(), 0)
  assert.equal(revoked.length, 3)
})

test('switch-source query builder, debug page clamping, and book prefix guard behave safely', async () => {
  assert.equal(clampDebugPage(undefined), 1)
  assert.equal(clampDebugPage(''), 1)
  assert.equal(clampDebugPage(0), 1)
  assert.equal(clampDebugPage(3.9), 3)
  assert.equal(clampDebugPage(99), 50)
  assert.equal(clampDebugPage('bad'), 1)

  const nextQuery = buildSwitchedReaderQuery(
    { type: 'ONLINE', title: 'Old Title', chapter: '2', extra: 'keep', arr: ['ignored'] },
    { type: 'ONLINE', name: 'New Title', progressChapterIdx: 1 },
    'ONLINE',
    'Fallback',
    5,
  )
  assert.deepEqual(nextQuery, {
    type: 'ONLINE',
    title: 'New Title',
    chapter: '5',
    extra: 'keep',
  })

  assert.equal(isCacheKeyForScopedBook('u:1::ONLINE:10::3', 'u:1::ONLINE:10'), true)
  assert.equal(isCacheKeyForScopedBook('u:1::ONLINE:100::3', 'u:1::ONLINE:10'), false)
  assert.equal(isCacheKeyForScopedBook('u:2::ONLINE:10::3', 'u:1::ONLINE:10'), false)

  // In-flight prefetch for an evicted oldBookId must not repopulate the cache after deleteBook
  await chapterCache.clear()
  let resolvePrefetch!: (val: { title: string; content: string }) => void
  chapterCache.schedulePrefetch(
    1,
    'ONLINE:10',
    0,
    5,
    () =>
      new Promise((resolve) => {
        resolvePrefetch = resolve
      }),
    [1],
  )
  await new Promise((r) => setTimeout(r, 10))
  await chapterCache.deleteBook(1, 'ONLINE:10')
  resolvePrefetch({ title: 'Stale', content: 'Old source body' })
  await new Promise((r) => setTimeout(r, 10))
  assert.equal(await chapterCache.get(1, 'ONLINE:10', 1), null)
  await chapterCache.clear()
})

test('highlight color validation and normalization only accept the 5 palette values', () => {
  assert.deepEqual([...HIGHLIGHT_COLORS], ['amber', 'green', 'blue', 'pink', 'purple'])
  for (const color of HIGHLIGHT_COLORS) {
    assert.equal(isValidHighlightColor(color), true)
    assert.equal(normalizeHighlightColor(color, 'blue'), color)
  }
  for (const bad of ['red', 'yellow', 'AMBER', '', null, undefined, 42, 'amber;color:red']) {
    assert.equal(isValidHighlightColor(bad), false)
    assert.equal(normalizeHighlightColor(bad), 'amber')
    assert.equal(normalizeHighlightColor(bad, 'purple'), 'purple')
  }
})

test('sanitizeExportFilename strips path traversal, forbidden chars, control chars, and reserved names', () => {
  assert.equal(sanitizeExportFilename('三体：地球往事', 'md'), '三体：地球往事.md')
  assert.equal(sanitizeExportFilename('a/b\\c:d*e?f"g<h>i|j', 'txt'), 'a_b_c_d_e_f_g_h_i_j.txt')
  assert.equal(sanitizeExportFilename('../../etc/passwd\u0000\r\n', 'md'), 'etc_passwd.md')
  assert.equal(sanitizeExportFilename('CON', 'md'), '_CON.md')
  assert.equal(sanitizeExportFilename('nul.txt', 'txt'), '_nul.txt.txt')
  assert.equal(sanitizeExportFilename('   ...///   ', 'md'), 'book-annotations.md')
  const longName = sanitizeExportFilename('书'.repeat(120), 'md')
  assert.ok(longName.endsWith('.md'))
  assert.ok(longName.length <= 83)
})

test('exportAnnotationsToMarkdown and exportAnnotationsToTxt format notes cleanly with zero generated HTML', () => {
  const fixedNow = new Date(2026, 11, 26, 23, 30, 0).getTime()
  const bookmarks = [
    {
      id: 11,
      bookId: 7,
      chapterIdx: 2,
      locator: 'ch:2:p:0',
      excerpt: '第三章书签摘录',
      note: '回头细读',
      createdAt: fixedNow - 60_000,
    },
    {
      id: 12,
      bookId: 7,
      chapterIdx: 0,
      locator: 'ch:0:p:1',
      excerpt: '第一章开篇\u0000摘录',
      note: null,
      createdAt: fixedNow - 120_000,
    },
  ]
  const highlights = [
    {
      id: 21,
      bookId: 7,
      chapterIdx: 0,
      startLocator: 'ch:0:p:3',
      endLocator: 'ch:0:p:3',
      excerpt: '第一行高亮\r\n第二行高亮',
      note: '第一行想法\n第二行想法',
      color: 'green' as const,
      createdAt: fixedNow - 30_000,
      updatedAt: fixedNow - 30_000,
    },
    {
      id: 22,
      bookId: 7,
      chapterIdx: 2,
      startLocator: 'ch:2:p:4',
      endLocator: null,
      excerpt: '未知颜色回退测试',
      note: '',
      color: 'invalid' as 'amber',
      createdAt: fixedNow - 10_000,
      updatedAt: fixedNow - 10_000,
    },
  ]

  const md = exportAnnotationsToMarkdown({
    bookTitle: '测试书名',
    author: '测试作者',
    bookmarks,
    highlights,
    chapterTitles: { 0: '序幕 启程' },
    exportedAt: fixedNow,
  })
  assert.ok(md.includes('# 测试书名 — 书签与高亮笔记'))
  assert.ok(md.includes('- 作者：测试作者'))
  assert.ok(md.includes('- 书签数：2 · 高亮数：2'))
  assert.ok(md.includes('## 序幕 启程'))
  assert.ok(md.includes('## 第 3 章'))
  assert.ok(md.indexOf('## 序幕 启程') < md.indexOf('## 第 3 章'))
  assert.ok(md.includes('第一章开篇摘录'))
  assert.ok(!md.includes('\u0000'))
  assert.ok(md.includes('- **[翠绿]**'))
  assert.ok(md.includes('  > 第一行高亮\n  > 第二行高亮'))
  assert.ok(md.includes('  - 笔记：第一行想法\n    第二行想法'))
  assert.ok(md.includes('- **[琥珀]**'))
  assert.ok(!/<\/?(?:div|span|mark|br|script|p|a)\b/i.test(md))

  const txt = exportAnnotationsToTxt({
    bookTitle: '测试书名',
    author: '测试作者',
    bookmarks,
    highlights,
    chapterTitles: { 0: '序幕 启程' },
    exportedAt: fixedNow,
  })
  assert.ok(txt.includes('测试书名 — 书签与高亮笔记'))
  assert.ok(txt.includes('作者：测试作者'))
  assert.ok(txt.includes('[序幕 启程]'))
  assert.ok(txt.includes('[第 3 章]'))
  assert.ok(txt.includes('高亮 [翠绿]'))
  assert.ok(txt.includes('高亮 [琥珀]'))
  assert.ok(txt.includes('备注：回头细读'))
  assert.ok(txt.includes('笔记：第一行想法'))
  assert.ok(!/<\/?(?:div|span|mark|br|script|p|a)\b/i.test(txt))

  const emptyMd = exportAnnotationsToMarkdown({
    bookTitle: '',
    bookmarks: [],
    highlights: [],
    exportedAt: fixedNow,
  })
  assert.ok(emptyMd.includes('# 未命名书籍 — 书签与高亮笔记'))
  assert.ok(emptyMd.includes('暂无书签与高亮记录。'))

  const emptyTxt = exportAnnotationsToTxt({
    bookTitle: '',
    bookmarks: [],
    highlights: [],
    exportedAt: fixedNow,
  })
  assert.ok(emptyTxt.includes('未命名书籍 — 书签与高亮笔记'))
  assert.ok(emptyTxt.includes('暂无书签与高亮记录。'))
})

test('formatReadingDuration and formatCharCount format stats accurately', () => {
  assert.equal(formatReadingDuration(0), '0 分钟')
  assert.equal(formatReadingDuration(-15), '0 分钟')
  assert.equal(formatReadingDuration(Number.NaN), '0 分钟')
  assert.equal(formatReadingDuration(45), '45 秒')
  assert.equal(formatReadingDuration(60), '1 分钟')
  assert.equal(formatReadingDuration(125), '2 分钟')
  assert.equal(formatReadingDuration(3600), '1 小时')
  assert.equal(formatReadingDuration(5400), '1 小时 30 分钟')
  assert.equal(formatReadingDuration(7265), '2 小时 1 分钟')

  assert.equal(formatCharCount(0), '0 字')
  assert.equal(formatCharCount(-5), '0 字')
  assert.equal(formatCharCount(950), '950 字')
  assert.equal(formatCharCount(12345), '1.2 万字')
})

test('getProbeStatusMeta distinguishes auto-disabled from manually disabled and all probe statuses', () => {
  const autoDisabled = getProbeStatusMeta('TIMEOUT', 1_700_000_000_000, false)
  assert.equal(autoDisabled.key, 'AUTO_DISABLED')
  assert.equal(autoDisabled.label, '自动停用')
  assert.equal(autoDisabled.badgeClass, 'badge-danger')
  assert.equal(autoDisabled.isAutoDisabled, true)
  assert.equal(autoDisabled.isFailing, true)

  // Manually disabled source (autoDisabledAt null) keeps its probe status instead of auto-disabled
  const manualNever = getProbeStatusMeta(null, null, false)
  assert.equal(manualNever.key, 'NEVER')
  assert.equal(manualNever.label, '未测')
  assert.equal(manualNever.isAutoDisabled, false)
  assert.equal(manualNever.isFailing, false)

  const manualError = getProbeStatusMeta('ERROR', undefined, false)
  assert.equal(manualError.key, 'ERROR')
  assert.equal(manualError.label, '失败')
  assert.equal(manualError.isAutoDisabled, false)
  assert.equal(manualError.isFailing, true)

  const manualOk = getProbeStatusMeta('OK', null, false)
  assert.equal(manualOk.key, 'OK')
  assert.equal(manualOk.label, '正常')
  assert.equal(manualOk.isAutoDisabled, false)
  assert.equal(manualOk.isFailing, false)

  // Re-enabled source with historical autoDisabledAt is no longer treated as auto-disabled
  const reEnabled = getProbeStatusMeta('OK', 1_700_000_000_000, true)
  assert.equal(reEnabled.key, 'OK')
  assert.equal(reEnabled.isAutoDisabled, false)

  const empty = getProbeStatusMeta('EMPTY', null, true)
  assert.equal(empty.key, 'EMPTY')
  assert.equal(empty.label, '空结果')
  assert.equal(empty.isFailing, true)

  const timeout = getProbeStatusMeta('TIMEOUT', null, true)
  assert.equal(timeout.key, 'TIMEOUT')
  assert.equal(timeout.label, '超时')
  assert.equal(timeout.isFailing, true)

  const ssrf = getProbeStatusMeta('SSRF_BLOCKED', null, true)
  assert.equal(ssrf.key, 'SSRF_BLOCKED')
  assert.equal(ssrf.label, 'SSRF 拦截')
  assert.equal(ssrf.badgeClass, 'badge-danger')
  assert.equal(ssrf.isFailing, true)
})

test('matchesProbeFilter partitions sources consistently across all filter pills', () => {
  const okSrc = { enabled: true, lastCheckStatus: 'OK' as const, autoDisabledAt: null }
  const emptySrc = { enabled: true, lastCheckStatus: 'EMPTY' as const, autoDisabledAt: null }
  const errSrc = { enabled: true, lastCheckStatus: 'ERROR' as const, autoDisabledAt: null }
  const timeoutSrc = { enabled: true, lastCheckStatus: 'TIMEOUT' as const, autoDisabledAt: null }
  const ssrfSrc = { enabled: true, lastCheckStatus: 'SSRF_BLOCKED' as const, autoDisabledAt: null }
  const manualDisabledErr = { enabled: false, lastCheckStatus: 'ERROR' as const, autoDisabledAt: null }
  const autoDisabledSrc = { enabled: false, lastCheckStatus: 'ERROR' as const, autoDisabledAt: 1_700_000_000_000 }
  const reEnabledSrc = { enabled: true, lastCheckStatus: 'OK' as const, autoDisabledAt: 1_700_000_000_000 }
  const neverSrc = { enabled: true, lastCheckStatus: null, autoDisabledAt: null }
  const manualDisabledNever = { enabled: false, lastCheckStatus: undefined, autoDisabledAt: null }

  const all = [
    okSrc,
    emptySrc,
    errSrc,
    timeoutSrc,
    ssrfSrc,
    manualDisabledErr,
    autoDisabledSrc,
    reEnabledSrc,
    neverSrc,
    manualDisabledNever,
  ]
  for (const s of all) {
    assert.equal(matchesProbeFilter(s, 'ALL'), true)
  }

  assert.equal(matchesProbeFilter(okSrc, 'OK'), true)
  assert.equal(matchesProbeFilter(reEnabledSrc, 'OK'), true)
  assert.equal(matchesProbeFilter(emptySrc, 'OK'), false)
  assert.equal(matchesProbeFilter(autoDisabledSrc, 'OK'), false)

  assert.equal(matchesProbeFilter(emptySrc, 'FAILING'), true)
  assert.equal(matchesProbeFilter(errSrc, 'FAILING'), true)
  assert.equal(matchesProbeFilter(timeoutSrc, 'FAILING'), true)
  assert.equal(matchesProbeFilter(ssrfSrc, 'FAILING'), true)
  assert.equal(matchesProbeFilter(manualDisabledErr, 'FAILING'), true)
  assert.equal(matchesProbeFilter(autoDisabledSrc, 'FAILING'), false)
  assert.equal(matchesProbeFilter(okSrc, 'FAILING'), false)
  assert.equal(matchesProbeFilter(neverSrc, 'FAILING'), false)

  assert.equal(matchesProbeFilter(autoDisabledSrc, 'AUTO_DISABLED'), true)
  assert.equal(matchesProbeFilter(manualDisabledErr, 'AUTO_DISABLED'), false)
  assert.equal(matchesProbeFilter(manualDisabledNever, 'AUTO_DISABLED'), false)
  assert.equal(matchesProbeFilter(reEnabledSrc, 'AUTO_DISABLED'), false)

  assert.equal(matchesProbeFilter(neverSrc, 'NEVER'), true)
  assert.equal(matchesProbeFilter(manualDisabledNever, 'NEVER'), true)
  assert.equal(matchesProbeFilter(okSrc, 'NEVER'), false)
  assert.equal(matchesProbeFilter(autoDisabledSrc, 'NEVER'), false)
})

test('formatNextSyncLabel handles disabled, manual, never-synced, overdue, and future schedules', () => {
  const now = 1_700_000_000_000
  const min = 60_000
  const hour = 3_600_000

  assert.equal(formatNextSyncLabel(now - 10 * min, 60, false, now), '已停用')
  assert.equal(formatNextSyncLabel(null, 0, false, now), '已停用')

  assert.equal(formatNextSyncLabel(now - 10 * min, 0, true, now), '手动')
  assert.equal(formatNextSyncLabel(null, 0, true, now), '手动')
  assert.equal(formatNextSyncLabel(now, -5, true, now), '手动')

  assert.equal(formatNextSyncLabel(null, 60, true, now), '待同步')
  assert.equal(formatNextSyncLabel(undefined, 120, true, now), '待同步')
  assert.equal(formatNextSyncLabel(0, 60, true, now), '待同步')

  assert.equal(formatNextSyncLabel(now - 60 * min, 60, true, now), '待同步')
  assert.equal(formatNextSyncLabel(now - 120 * min, 60, true, now), '待同步')

  assert.equal(formatNextSyncLabel(now - 59.5 * min, 60, true, now), '约 1 分钟内')
  assert.equal(formatNextSyncLabel(now - 40 * min, 60, true, now), '约 20 分钟后')
  assert.equal(formatNextSyncLabel(now - 0.2 * min, 60, true, now), '约 1 小时后')
  assert.equal(formatNextSyncLabel(now - 60 * min, 180, true, now), '约 2 小时后')
  assert.equal(formatNextSyncLabel(now - 10 * min, 24 * 60, true, now), '约 1 天后')
  assert.equal(formatNextSyncLabel(now - 2 * hour, 74 * 60, true, now), '约 3 天后')
})

test('formatFallbackBadge returns concise label only when fallbackUsed is true', () => {
  assert.equal(formatFallbackBadge(null), null)
  assert.equal(formatFallbackBadge(undefined), null)
  assert.equal(formatFallbackBadge({ fallbackUsed: false, fallbackSourceName: '备用源A' }), null)
  assert.equal(formatFallbackBadge({ fallbackSourceName: '备用源A' }), null)
  assert.equal(
    formatFallbackBadge({ fallbackUsed: true, fallbackSourceName: '备用源A' }),
    '已自动补章 · 来自 备用源A',
  )
  assert.equal(
    formatFallbackBadge({ fallbackUsed: true, fallbackSourceName: '  备用源B\u0000\n  ' }),
    '已自动补章 · 来自 备用源B',
  )
  assert.equal(formatFallbackBadge({ fallbackUsed: true, fallbackSourceName: '' }), '已自动补章')
  assert.equal(formatFallbackBadge({ fallbackUsed: true, fallbackSourceName: null }), '已自动补章')
})

test('formatArchiveSummary formats chapter counts in stable order and guards invalid values', () => {
  assert.equal(
    formatArchiveSummary({
      archivedChapters: 180,
      fallbackChapters: 12,
      skippedChapters: 5,
      failedChapters: 3,
    }),
    '已导出 180 章 · 补章 12 · 跳过 5 · 失败 3',
  )
  assert.equal(
    formatArchiveSummary({
      archivedChapters: 0,
      fallbackChapters: 0,
      skippedChapters: 0,
      failedChapters: 0,
    }),
    '已导出 0 章 · 补章 0 · 跳过 0 · 失败 0',
  )
  assert.equal(
    formatArchiveSummary({
      archivedChapters: 42.9,
      fallbackChapters: -3,
      skippedChapters: Number.NaN,
      failedChapters: Number.POSITIVE_INFINITY,
    }),
    '已导出 42 章 · 补章 0 · 跳过 0 · 失败 0',
  )
})

test('buildLocalBookDownloadName sanitizes illegal chars, traversal, reserved names, and duplicate extensions', () => {
  assert.equal(buildLocalBookDownloadName('三体：地球往事', 'LOCAL_EPUB'), '三体：地球往事.epub')
  assert.equal(buildLocalBookDownloadName('雪中悍刀行', 'LOCAL_TXT'), '雪中悍刀行.txt')
  assert.equal(buildLocalBookDownloadName('示例书籍.epub', 'EPUB'), '示例书籍.epub')
  assert.equal(buildLocalBookDownloadName('示例书籍.TXT', 'LOCAL_TXT'), '示例书籍.txt')
  assert.equal(buildLocalBookDownloadName('三体.epub', 'LOCAL_TXT'), '三体.epub.txt')
  assert.equal(buildLocalBookDownloadName('../../etc/passwd\u0000\r\n', 'LOCAL_EPUB'), 'etc_passwd.epub')
  assert.equal(buildLocalBookDownloadName('a/b\\c:d*e?f"g<h>i|j', 'LOCAL_TXT'), 'a_b_c_d_e_f_g_h_i_j.txt')
  assert.equal(buildLocalBookDownloadName('CON', 'LOCAL_EPUB'), '_CON.epub')
  assert.equal(buildLocalBookDownloadName('   .epub   ', 'LOCAL_EPUB'), 'book.epub')
  assert.equal(buildLocalBookDownloadName('', 'LOCAL_TXT'), 'book.txt')
  const longName = buildLocalBookDownloadName('书'.repeat(120), 'LOCAL_EPUB')
  assert.ok(longName.endsWith('.epub'))
  assert.ok(longName.length <= 85)
})

test('aggregateSearchResults normalizes fullwidth/whitespace/case, deduplicates (sourceId, bookUrl), and ranks sources', () => {
  assert.deepEqual(aggregateSearchResults([]), [])

  const dupLower = {
    key: 'dup-1',
    sourceId: 10,
    bookUrl: 'https://s10.example/book/1',
    name: 'Ｓｔａｒ\u3000Ｏｄｙｓｓｅｙ',
    author: 'Ａｌｉｃｅ   Ｓｍｉｔｈ',
    coverUrl: 'https://img.example/cover.jpg',
    intro: '完整简介',
    latestChapter: null,
    latencyMs: 320,
    healthScore: 70,
  }
  const dupBetter = {
    key: 'dup-2',
    sourceId: 10,
    bookUrl: 'https://s10.example/book/1 ',
    name: 'Star Odyssey',
    author: 'alice smith',
    coverUrl: null,
    intro: null,
    latestChapter: '第 120 章',
    latencyMs: 180,
    healthScore: 85,
  }
  const bestAlt = {
    key: 'src-2',
    sourceId: 20,
    bookUrl: 'https://s20.example/book/9',
    name: '  star   odyssey ',
    author: 'Alice\u3000Smith',
    coverUrl: null,
    intro: null,
    latestChapter: '第 121 章',
    latencyMs: 90,
    healthScore: 95,
  }
  const tieHealthSlower = {
    key: 'src-3',
    sourceId: 30,
    bookUrl: 'https://s30.example/book/5',
    name: 'STAR ODYSSEY',
    author: 'ALICE SMITH',
    coverUrl: null,
    intro: null,
    latestChapter: null,
    latencyMs: 250,
    healthScore: 95,
  }
  const sameSourceDifferentUrl = {
    key: 'src-10-b',
    sourceId: 10,
    bookUrl: 'https://s10.example/book/2',
    name: 'Star Odyssey',
    author: 'Alice Smith',
    coverUrl: null,
    intro: null,
    latestChapter: null,
    latencyMs: 400,
    healthScore: 70,
  }
  const nullHealthFirst = {
    key: 'null-1',
    sourceId: null,
    bookUrl: null,
    name: 'Star Odyssey',
    author: 'Alice Smith',
    coverUrl: null,
    intro: null,
    latestChapter: null,
    latencyMs: 50,
    healthScore: null,
  }
  const nullHealthNullLatA = {
    key: 'null-2',
    sourceId: null,
    bookUrl: null,
    name: 'Star Odyssey',
    author: 'Alice Smith',
    coverUrl: null,
    intro: null,
    latestChapter: null,
    latencyMs: null,
    healthScore: null,
  }
  const nullHealthNullLatB = {
    key: 'null-3',
    sourceId: null,
    bookUrl: null,
    name: 'Star Odyssey',
    author: 'Alice Smith',
    coverUrl: null,
    intro: null,
    latestChapter: null,
    latencyMs: null,
    healthScore: null,
  }
  const distinctAuthor = {
    key: 'other-author',
    sourceId: 40,
    bookUrl: 'https://s40.example/book/1',
    name: 'Star Odyssey',
    author: 'Bob Jones',
    coverUrl: null,
    intro: null,
    latestChapter: null,
    latencyMs: 100,
    healthScore: 80,
  }
  const unnamedA = {
    key: 'unnamed-a',
    sourceId: 50,
    bookUrl: 'https://s50.example/a',
    name: '   ',
    author: '',
    latencyMs: 100,
    healthScore: 80,
  }
  const unnamedB = {
    key: 'unnamed-b',
    sourceId: 51,
    bookUrl: 'https://s51.example/b',
    name: '',
    author: '',
    latencyMs: 120,
    healthScore: 75,
  }

  const groups = aggregateSearchResults([
    dupLower,
    dupBetter,
    bestAlt,
    tieHealthSlower,
    sameSourceDifferentUrl,
    nullHealthFirst,
    nullHealthNullLatA,
    nullHealthNullLatB,
    distinctAuthor,
    unnamedA,
    unnamedB,
  ])

  assert.equal(groups.length, 4)

  const main = groups[0]!
  assert.equal(main.sourceCount, 7)
  assert.equal(main.primary.key, 'src-2')
  assert.equal(main.coverUrl, 'https://img.example/cover.jpg')
  assert.equal(main.intro, '完整简介')
  assert.equal(main.latestChapter, '第 121 章')
  assert.deepEqual(
    main.alternates.map((item) => item.key),
    ['src-3', 'dup-2', 'src-10-b', 'null-1', 'null-2', 'null-3'],
  )
  // Dedup winner inherited missing coverUrl & intro without mutating input objects
  assert.equal(main.alternates[1]?.coverUrl, 'https://img.example/cover.jpg')
  assert.equal(main.alternates[1]?.intro, '完整简介')
  assert.equal(dupBetter.coverUrl, null)
  assert.equal(dupBetter.intro, null)

  // Distinct author and unnamed entries remain separate groups in first-seen order
  assert.equal(groups[1]?.primary.key, 'other-author')
  assert.equal(groups[1]?.sourceCount, 1)
  assert.equal(groups[2]?.primary.key, 'unnamed-a')
  assert.equal(groups[3]?.primary.key, 'unnamed-b')
})

test('formatProbeJobProgress handles null, total=0, running, stopping, cancelled, error, and finished states', () => {
  assert.deepEqual(formatProbeJobProgress(null), { pct: 0, summaryText: '暂无体检任务' })
  assert.deepEqual(formatProbeJobProgress(undefined), { pct: 0, summaryText: '暂无体检任务' })

  const emptyTotal = formatProbeJobProgress({
    running: false,
    cancelled: false,
    total: 0,
    processed: 0,
    ok: 0,
    empty: 0,
    timeout: 0,
    ssrfBlocked: 0,
    error: 0,
    autoDisabledCount: 0,
  })
  assert.equal(emptyTotal.pct, 0)
  assert.equal(
    emptyTotal.summaryText,
    '体检完成（0/0，0%） · 正常 0 · 空结果 0 · 超时 0 · SSRF 0 · 失败 0 · 已自动停用 0',
  )

  const zeroTotalNonZeroProcessed = formatProbeJobProgress({
    running: true,
    cancelled: false,
    total: 0,
    processed: 5,
    ok: Number.NaN,
    error: -2,
  })
  assert.equal(zeroTotalNonZeroProcessed.pct, 0)
  assert.ok(zeroTotalNonZeroProcessed.summaryText.startsWith('体检中（5/0，0%）'))
  assert.ok(zeroTotalNonZeroProcessed.summaryText.includes('正常 0 · 空结果 0 · 超时 0 · SSRF 0 · 失败 0 · 已自动停用 0'))

  const running = formatProbeJobProgress({
    running: true,
    cancelled: false,
    total: 200,
    processed: 50,
    ok: 30,
    empty: 8,
    timeout: 6,
    ssrfBlocked: 2,
    error: 4,
    autoDisabledCount: 3,
  })
  assert.equal(running.pct, 25)
  assert.equal(
    running.summaryText,
    '体检中（50/200，25%） · 正常 30 · 空结果 8 · 超时 6 · SSRF 2 · 失败 4 · 已自动停用 3',
  )

  const stopping = formatProbeJobProgress({
    running: true,
    cancelled: true,
    total: 100,
    processed: 40,
    ok: 38,
    error: 2,
  })
  assert.equal(stopping.pct, 40)
  assert.ok(stopping.summaryText.startsWith('停止中（40/100，40%）'))

  const cancelled = formatProbeJobProgress({
    running: false,
    cancelled: true,
    total: 100,
    processed: 42,
    ok: 40,
    timeout: 2,
  })
  assert.equal(cancelled.pct, 42)
  assert.equal(
    cancelled.summaryText,
    '已停止（42/100，42%） · 正常 40 · 空结果 0 · 超时 2 · SSRF 0 · 失败 0 · 已自动停用 0',
  )

  const finished = formatProbeJobProgress({
    running: false,
    cancelled: false,
    total: 80,
    processed: 95,
    ok: 70,
    empty: 5,
    timeout: 2,
    ssrfBlocked: 1,
    error: 2,
    autoDisabledCount: 1,
  })
  assert.equal(finished.pct, 100)
  assert.equal(
    finished.summaryText,
    '体检完成（80/80，100%） · 正常 70 · 空结果 5 · 超时 2 · SSRF 1 · 失败 2 · 已自动停用 1',
  )

  const failed = formatProbeJobProgress({
    running: false,
    cancelled: false,
    total: 50,
    processed: 10,
    ok: 9,
    error: 1,
    errorMessage: '  执行器异常\n  ',
  })
  assert.equal(failed.pct, 20)
  assert.ok(failed.summaryText.startsWith('体检异常（10/50，20%）：执行器异常 · 正常 9'))
})

test('normalizeSearchTitle trims, collapses whitespace, lowercases, and strips wrapping brackets conservatively', () => {
  assert.equal(normalizeSearchTitle('  蛊真人  '), '蛊真人')
  assert.equal(normalizeSearchTitle('《蛊真人》'), '蛊真人')
  assert.equal(normalizeSearchTitle('「  蛊真人  」'), '蛊真人')
  assert.equal(normalizeSearchTitle('【蛊真人】'), '蛊真人')
  assert.equal(normalizeSearchTitle('『蛊真人』'), '蛊真人')
  assert.equal(normalizeSearchTitle('《【蛊真人】》'), '蛊真人')
  assert.equal(normalizeSearchTitle('  Ｓｔａｒ\u3000Ｏｄｙｓｓｅｙ  '), 'star odyssey')
  assert.equal(normalizeSearchTitle('蛊真人野史'), '蛊真人野史')
  assert.equal(normalizeSearchTitle('《蛊真人》前传'), '《蛊真人》前传')
  assert.equal(normalizeSearchTitle('《甲》与《乙》'), '《甲》与《乙》')
  assert.equal(normalizeSearchTitle('《》'), '《》')
  assert.equal(normalizeSearchTitle('   '), '')
  assert.equal(normalizeSearchTitle(null), '')
})

test('titleMatchRank and countExactTitleMatches exclude fanfics and author-only matches', () => {
  assert.equal(titleMatchRank('蛊真人', '蛊真人'), 0)
  assert.equal(titleMatchRank('《蛊真人》', '蛊真人'), 0)
  assert.equal(titleMatchRank('「蛊真人」', '《蛊真人》'), 0)
  assert.equal(titleMatchRank('蛊真人野史', '蛊真人'), 1)
  assert.equal(titleMatchRank('蛊真人前传', '蛊真人'), 1)
  assert.equal(titleMatchRank('大爱仙尊之蛊真人', '蛊真人'), 2)
  assert.equal(titleMatchRank('捉蛊记', '蛊真人'), 3)
  assert.equal(titleMatchRank('', '蛊真人'), 3)
  assert.equal(titleMatchRank('蛊真人', '   '), 3)

  assert.equal(isExactTitleMatch('《蛊真人》', '蛊真人'), true)
  assert.equal(isExactTitleMatch('蛊真人野史', '蛊真人'), false)

  const hits = [
    { name: '蛊真人野史', author: '甲' },
    { name: '蛊真人前传', author: '乙' },
    { name: '捉蛊记', author: '蛊真人' }, // author matches, title does NOT
    { name: '《蛊真人》', author: '蛊真人' },
    { name: '蛊真人', author: '佚名' },
  ]
  assert.equal(countExactTitleMatches(hits, '蛊真人'), 2)
  assert.equal(countExactTitleMatches(hits.slice(0, 3), '蛊真人'), 0)
  assert.equal(countExactTitleMatches(hits, ''), 0)
  assert.equal(countExactTitleMatches([], '蛊真人'), 0)
})

test('sortSearchResults and aggregateSearchResults/sortAggregatedSearchGroups pin exact title hits first with secondary tie-breaks', () => {
  const flatItems = [
    {
      key: 'unrelated-top-health',
      sourceId: 1,
      bookUrl: 'https://s1.example/a',
      name: '捉蛊记',
      author: '蛊真人',
      healthScore: 99,
      latencyMs: 50,
    },
    {
      key: 'fanfic-prefix',
      sourceId: 2,
      bookUrl: 'https://s2.example/b',
      name: '蛊真人野史',
      author: '作者B',
      healthScore: 95,
      latencyMs: 80,
    },
    {
      key: 'includes-hit',
      sourceId: 3,
      bookUrl: 'https://s3.example/c',
      name: '大爱仙尊之蛊真人',
      author: '作者C',
      healthScore: 98,
      latencyMs: 40,
    },
    {
      key: 'exact-lower-health',
      sourceId: 4,
      bookUrl: 'https://s4.example/d',
      name: '蛊真人',
      author: '蛊真人',
      healthScore: 70,
      latencyMs: 250,
    },
    {
      key: 'exact-high-health-slow',
      sourceId: 5,
      bookUrl: 'https://s5.example/e',
      name: '《蛊真人》',
      author: '蛊真人',
      healthScore: 90,
      latencyMs: 300,
    },
    {
      key: 'exact-high-health-fast',
      sourceId: 6,
      bookUrl: 'https://s6.example/f',
      name: '蛊真人',
      author: '蛊真人',
      healthScore: 90,
      latencyMs: 120,
    },
  ]

  assert.deepEqual(
    sortSearchResults(flatItems, '蛊真人').map((item) => item.key),
    [
      'exact-high-health-fast',
      'exact-high-health-slow',
      'exact-lower-health',
      'fanfic-prefix',
      'includes-hit',
      'unrelated-top-health',
    ],
  )
  // Blank query preserves original order
  assert.deepEqual(
    sortSearchResults(flatItems, '   ').map((item) => item.key),
    flatItems.map((item) => item.key),
  )

  const aggregatedInput = [
    // Unrelated group with 3 sources and highest health
    { key: 'u1', sourceId: 10, bookUrl: 'https://a/1', name: '捉蛊记', author: '蛊真人', healthScore: 99, latencyMs: 50 },
    { key: 'u2', sourceId: 11, bookUrl: 'https://a/2', name: '捉蛊记', author: '蛊真人', healthScore: 98, latencyMs: 60 },
    { key: 'u3', sourceId: 12, bookUrl: 'https://a/3', name: '捉蛊记', author: '蛊真人', healthScore: 97, latencyMs: 70 },
    // Fanfic group with 2 sources
    { key: 'f1', sourceId: 20, bookUrl: 'https://b/1', name: '蛊真人野史', author: '乙', healthScore: 95, latencyMs: 60 },
    { key: 'f2', sourceId: 21, bookUrl: 'https://b/2', name: '蛊真人野史', author: '乙', healthScore: 94, latencyMs: 70 },
    // Exact group A: 1 source, higher health
    { key: 'ea1', sourceId: 30, bookUrl: 'https://c/1', name: '蛊真人', author: '作者A', healthScore: 96, latencyMs: 100 },
    // Exact group B: 2 sources, lower health (wins tie on rank 0 by sourceCount desc)
    { key: 'eb1', sourceId: 40, bookUrl: 'https://d/1', name: '蛊真人', author: '蛊真人', healthScore: 70, latencyMs: 300 },
    { key: 'eb2', sourceId: 41, bookUrl: 'https://d/2', name: '蛊真人', author: '蛊真人', healthScore: 65, latencyMs: 400 },
  ]

  const rankedGroups = aggregateSearchResults(aggregatedInput, '蛊真人')
  assert.deepEqual(
    rankedGroups.map((g) => g.primary.key),
    ['eb1', 'ea1', 'f1', 'u1'],
  )
  assert.equal(countExactTitleMatches(rankedGroups, '蛊真人'), 2)

  // Calling sortAggregatedSearchGroups directly matches aggregateSearchResults(..., query)
  const unrankedGroups = aggregateSearchResults(aggregatedInput)
  assert.equal(unrankedGroups[0]?.primary.key, 'u1')
  assert.deepEqual(
    sortAggregatedSearchGroups(unrankedGroups, '蛊真人').map((g) => g.primary.key),
    ['eb1', 'ea1', 'f1', 'u1'],
  )
})

test('shouldAutoContinueSearch respects exact hits, hasMore, batch cap, time budget, offset progress, and cancellation', () => {
  const base = {
    query: '蛊真人',
    exactMatchCount: 0,
    hasMore: true,
    nextOffset: 30,
    previousOffset: 0,
    batchesCompleted: 1,
    elapsedMs: 1200,
    cancelled: false,
  }

  assert.equal(SEARCH_MAX_AUTO_BATCHES, 5)
  assert.equal(SEARCH_AUTO_TIME_BUDGET_MS, 10_000)

  assert.equal(shouldAutoContinueSearch(base), true)
  assert.equal(shouldAutoContinueSearch({ ...base, batchesCompleted: 4, nextOffset: 120, previousOffset: 90 }), true)
  // Stops immediately when an exact title match is found
  assert.equal(shouldAutoContinueSearch({ ...base, exactMatchCount: 1 }), false)
  // Stops when no more sources remain
  assert.equal(shouldAutoContinueSearch({ ...base, hasMore: false }), false)
  assert.equal(shouldAutoContinueSearch({ ...base, nextOffset: null }), false)
  // Stops if backend fails to advance offset
  assert.equal(shouldAutoContinueSearch({ ...base, nextOffset: 0, previousOffset: 0 }), false)
  assert.equal(shouldAutoContinueSearch({ ...base, nextOffset: 30, previousOffset: 60 }), false)
  // Stops at maxAutoBatches (1 initial + 4 extra = 5 total)
  assert.equal(shouldAutoContinueSearch({ ...base, batchesCompleted: 5 }), false)
  assert.equal(shouldAutoContinueSearch({ ...base, batchesCompleted: 2, maxAutoBatches: 2 }), false)
  // Stops at soft wall-clock time budget
  assert.equal(shouldAutoContinueSearch({ ...base, elapsedMs: 10_000 }), false)
  assert.equal(shouldAutoContinueSearch({ ...base, elapsedMs: 10_500 }), false)
  assert.equal(shouldAutoContinueSearch({ ...base, elapsedMs: 2_500, softTimeBudgetMs: 2_000 }), false)
  // Stops when cancelled, errored, or query is blank
  assert.equal(shouldAutoContinueSearch({ ...base, cancelled: true }), false)
  assert.equal(shouldAutoContinueSearch({ ...base, hadError: true }), false)
  assert.equal(shouldAutoContinueSearch({ ...base, query: '   ' }), false)
})

test('cleanAuthorDisplay strips conservative author prefixes and trailing 著 without harming names', () => {
  assert.equal(cleanAuthorDisplay('作者：蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('作者: 蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('作 者：蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('作 者 :  蛊真人 '), '蛊真人')
  assert.equal(cleanAuthorDisplay('作者：作者：蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('作者：：蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('文/蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('文／蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('文：蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('文: 蛊真人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('： 野史编织者'), '野史编织者')
  assert.equal(cleanAuthorDisplay(': 野史编织者'), '野史编织者')
  assert.equal(cleanAuthorDisplay('蛊真人著'), '蛊真人')
  assert.equal(cleanAuthorDisplay('蛊真人 著'), '蛊真人')
  assert.equal(cleanAuthorDisplay('蛊真人\u3000\u3000著'), '蛊真人')
  assert.equal(cleanAuthorDisplay('作者：蛊真人著'), '蛊真人')
  assert.equal(cleanAuthorDisplay('著'), '著')
  assert.equal(cleanAuthorDisplay('  著  '), '著')
  assert.equal(cleanAuthorDisplay('作者：著'), '著')
  assert.equal(cleanAuthorDisplay('蛊真人x'), '蛊真人x')
  assert.equal(cleanAuthorDisplay('蛊真人著著'), '蛊真人著')
  assert.equal(cleanAuthorDisplay('文豪野犬'), '文豪野犬')
  assert.equal(cleanAuthorDisplay('作者甲'), '作者甲')
  assert.equal(cleanAuthorDisplay('著书立说'), '著书立说')
  assert.equal(cleanAuthorDisplay('蛊\u0000真\u200b人'), '蛊真人')
  assert.equal(cleanAuthorDisplay('作者：'), '')
  assert.equal(cleanAuthorDisplay('：'), '')
  assert.equal(cleanAuthorDisplay('   \u3000  '), '')
  assert.equal(cleanAuthorDisplay(''), '')
  assert.equal(cleanAuthorDisplay(null), '')
  assert.equal(cleanAuthorDisplay(undefined), '')
})

test('aggregateSearchResults merges author prefix/suffix variants and keeps distinct suffixes separate', () => {
  const groups = aggregateSearchResults(
    [
      {
        key: 'aikan',
        sourceId: 1,
        bookUrl: 'https://aikan.example/book/1',
        name: '蛊真人',
        author: '作者：蛊真人',
        healthScore: 95,
        latencyMs: 120,
      },
      {
        key: 'ting',
        sourceId: 2,
        bookUrl: 'https://ting.example/book/1',
        name: '蛊真人',
        author: '蛊真人',
        healthScore: 90,
        latencyMs: 150,
      },
      {
        key: 'zhu',
        sourceId: 3,
        bookUrl: 'https://zhu.example/book/1',
        name: '蛊真人',
        author: '蛊真人著',
        healthScore: 85,
        latencyMs: 200,
      },
      {
        key: 'colon',
        sourceId: 4,
        bookUrl: 'https://colon.example/book/1',
        name: '蛊真人',
        author: '： 蛊真人',
        healthScore: 80,
        latencyMs: 220,
      },
      {
        key: 'distinct-suffix',
        sourceId: 5,
        bookUrl: 'https://other.example/book/1',
        name: '蛊真人',
        author: '蛊真人x',
        healthScore: 99,
        latencyMs: 50,
      },
      {
        key: 'label-only-primary',
        sourceId: 6,
        bookUrl: 'https://empty1.example/book/1',
        name: '野史录',
        author: '作者：',
        healthScore: 95,
        latencyMs: 100,
      },
      {
        key: 'label-only-fallback',
        sourceId: 7,
        bookUrl: 'https://empty2.example/book/1',
        name: '野史录',
        author: '： 野史编织者',
        healthScore: 80,
        latencyMs: 150,
      },
    ],
    '蛊真人',
  )

  assert.equal(groups.length, 4)

  const merged = groups[0]!
  assert.equal(merged.name, '蛊真人')
  assert.equal(merged.author, '蛊真人')
  assert.equal(merged.sourceCount, 4)
  assert.deepEqual(
    [merged.primary.key, ...merged.alternates.map((item) => item.key)],
    ['aikan', 'ting', 'zhu', 'colon'],
  )

  const distinct = groups[1]!
  assert.equal(distinct.author, '蛊真人x')
  assert.equal(distinct.sourceCount, 1)
  assert.equal(distinct.primary.key, 'distinct-suffix')

  const labelOnlyPrimary = groups[2]!
  assert.equal(labelOnlyPrimary.primary.key, 'label-only-primary')
  assert.equal(labelOnlyPrimary.author, '')
  const labelOnlyFallback = groups[3]!
  assert.equal(labelOnlyFallback.primary.key, 'label-only-fallback')
  assert.equal(labelOnlyFallback.author, '野史编织者')
})

test('buildRecoveryProbeRequest and formatProbeJobProgress recoveryOnly mode produce crisp payloads and messages', () => {
  assert.deepEqual(buildRecoveryProbeRequest('PUBLIC'), {
    scope: 'PUBLIC',
    recoveryOnly: true,
  })
  assert.deepEqual(buildRecoveryProbeRequest('PRIVATE', '   '), {
    scope: 'PRIVATE',
    recoveryOnly: true,
  })
  assert.deepEqual(buildRecoveryProbeRequest('PUBLIC', '  星辰  '), {
    scope: 'PUBLIC',
    recoveryOnly: true,
    keyword: '星辰',
  })
  assert.equal(buildRecoveryProbeRequest('PRIVATE', 'a'.repeat(50)).keyword?.length, 32)

  assert.deepEqual(formatProbeJobProgress(null, { recoveryOnly: true }), {
    pct: 0,
    summaryText: '暂无回血复测任务',
  })

  const running = formatProbeJobProgress(
    {
      running: true,
      cancelled: false,
      total: 400,
      processed: 100,
      ok: 12,
      empty: 20,
      timeout: 30,
      ssrfBlocked: 3,
      error: 35,
    },
    { recoveryOnly: true },
  )
  assert.equal(running.pct, 25)
  assert.equal(
    running.summaryText,
    '回血复测中（100/400，25%） · 已恢复 12 · 空结果 20 · 超时 30 · SSRF 3 · 失败 35',
  )

  const stopping = formatProbeJobProgress(
    {
      running: true,
      cancelled: true,
      total: 50,
      processed: 25,
      ok: 4,
      error: 21,
    },
    { recoveryOnly: true },
  )
  assert.equal(stopping.pct, 50)
  assert.ok(stopping.summaryText.startsWith('停止中（25/50，50%） · 已恢复 4'))

  const cancelled = formatProbeJobProgress(
    {
      running: false,
      cancelled: true,
      total: 50,
      processed: 20,
      ok: 3,
    },
    { recoveryOnly: true },
  )
  assert.equal(cancelled.pct, 40)
  assert.equal(cancelled.summaryText, '回血复测已停止：检查 20/50 个自动停用源，恢复 3 个')

  const failed = formatProbeJobProgress(
    {
      running: false,
      cancelled: false,
      total: 50,
      processed: 10,
      ok: 2,
      errorMessage: ' 数据库异常 ',
    },
    { recoveryOnly: true },
  )
  assert.equal(failed.pct, 20)
  assert.equal(failed.summaryText, '回血复测异常（10/50，20%）：数据库异常 · 已恢复 2 个')

  const finished = formatProbeJobProgress(
    {
      running: false,
      cancelled: false,
      total: 468,
      processed: 468,
      ok: 19,
      empty: 100,
      timeout: 50,
      ssrfBlocked: 9,
      error: 290,
    },
    { recoveryOnly: true },
  )
  assert.equal(finished.pct, 100)
  assert.equal(finished.summaryText, '回血复测完成：检查 468 个自动停用源，恢复 19 个')

  const emptyFinished = formatProbeJobProgress(
    {
      running: false,
      cancelled: false,
      total: 0,
      processed: 0,
      ok: 0,
    },
    { recoveryOnly: true },
  )
  assert.equal(emptyFinished.pct, 0)
  assert.equal(emptyFinished.summaryText, '回血复测完成：检查 0 个自动停用源，恢复 0 个')
})

test('clampExportChapters enforces 1..5000 bounds and presets include 2000 and 5000', () => {
  assert.equal(EXPORT_MAX_CHAPTERS, 5000)
  assert.deepEqual(
    EXPORT_CHAPTER_PRESETS.map((p) => p.value),
    [50, 200, 500, 1000, 2000, 5000],
  )
  assert.equal(clampExportChapters(undefined), 200)
  assert.equal(clampExportChapters(null), 200)
  assert.equal(clampExportChapters(''), 200)
  assert.equal(clampExportChapters('   '), 200)
  assert.equal(clampExportChapters(true), 200)
  assert.equal(clampExportChapters(Number.NaN), 200)
  assert.equal(clampExportChapters(Number.POSITIVE_INFINITY), 200)
  assert.equal(clampExportChapters('invalid'), 200)
  assert.equal(clampExportChapters(0), 1)
  assert.equal(clampExportChapters(-10), 1)
  assert.equal(clampExportChapters(1), 1)
  assert.equal(clampExportChapters(42.9), 42)
  assert.equal(clampExportChapters('2000'), 2000)
  assert.equal(clampExportChapters(5000), 5000)
  assert.equal(clampExportChapters(99999), 5000)
})

test('computeCacheRangePreview handles AFTER presets, end-of-book clamping, unknown totals, and ALL_UNCACHED', () => {
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'AFTER', startIndex: 0, count: 50, totalCount: 1000 }),
    {
      startIndex: 0,
      endIndex: 50,
      plannedCount: 50,
      label: '第 1 - 50 章（共 50 章）',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'AFTER', startIndex: 10, count: 200, totalCount: 1000 }),
    {
      startIndex: 10,
      endIndex: 210,
      plannedCount: 200,
      label: '第 11 - 210 章（共 200 章）',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'AFTER', startIndex: 95, count: 50, totalCount: 100 }),
    {
      startIndex: 95,
      endIndex: 100,
      plannedCount: 5,
      label: '第 96 - 100 章（共 5 章）',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'AFTER', startIndex: 100, count: 50, totalCount: 100 }),
    {
      startIndex: 100,
      endIndex: 100,
      plannedCount: 0,
      label: '已到最后一章，无可缓存范围',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'AFTER', startIndex: 5, count: 50, totalCount: 0 }),
    {
      startIndex: 5,
      endIndex: 55,
      plannedCount: 50,
      label: '第 6 - 55 章（共 50 章）',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'ALL_UNCACHED', startIndex: 0, totalCount: 500, cachedCount: 120 }),
    {
      startIndex: 0,
      endIndex: 500,
      plannedCount: 380,
      label: '全部未缓存（约 380 章）',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'ALL_UNCACHED', startIndex: 0, totalCount: 100, cachedCount: 150 }),
    {
      startIndex: 0,
      endIndex: 100,
      plannedCount: 0,
      label: '全部未缓存（约 0 章）',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'ALL_UNCACHED', startIndex: 0, totalCount: 0, cachedCount: 0 }),
    {
      startIndex: 0,
      endIndex: 0,
      plannedCount: 0,
      label: '全部未缓存',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'RETRY_FAILED', startIndex: 0, count: 4, totalCount: 100 }),
    {
      startIndex: 0,
      endIndex: 100,
      plannedCount: 4,
      label: '重试失败章（4 章）',
    },
  )
  assert.deepEqual(
    computeCacheRangePreview({ mode: 'RETRY_FAILED', startIndex: 0, totalCount: 100 }),
    {
      startIndex: 0,
      endIndex: 100,
      plannedCount: 0,
      label: '重试失败章',
    },
  )
})

test('formatCacheProgressText formats running, stopping, cancelled, error, and completed states safely', () => {
  assert.equal(formatCacheProgressText(null), '暂无缓存任务')
  assert.equal(formatCacheProgressText(undefined), '暂无缓存任务')

  assert.equal(
    formatCacheProgressText({
      running: true,
      cancelled: false,
      total: 50,
      processed: 18,
      cached: 12,
      skipped: 4,
      failed: 2,
    }),
    '缓存中 18 / 50 · 新增 12 · 跳过 4 · 失败 2',
  )
  assert.equal(
    formatCacheProgressText({
      running: true,
      cancelled: true,
      total: 50,
      processed: 20,
      cached: 15,
      skipped: 3,
      failed: 2,
    }),
    '取消中 20 / 50 · 新增 15 · 跳过 3 · 失败 2',
  )
  assert.equal(
    formatCacheProgressText({
      running: false,
      cancelled: true,
      total: 50,
      processed: 22,
      cached: 18,
      skipped: 2,
      failed: 2,
    }),
    '已取消（22 / 50）· 新增 18 · 跳过 2 · 失败 2',
  )
  assert.equal(
    formatCacheProgressText({
      running: false,
      cancelled: false,
      total: 50,
      processed: 10,
      cached: 7,
      skipped: 1,
      failed: 2,
      errorMessage: '  网络\u0000中断 \n ',
    }),
    '缓存异常（10 / 50）：网络中断 · 新增 7 · 跳过 1 · 失败 2',
  )
  assert.equal(
    formatCacheProgressText({
      running: false,
      cancelled: false,
      total: 50,
      processed: 80,
      cached: 45,
      skipped: -3,
      failed: Number.NaN,
    }),
    '缓存完成（50 / 50）· 新增 45 · 跳过 0 · 失败 0',
  )
})

test('formatCacheSpeedEta calculates fetched throughput and ETA while guarding skipped-only, completed, and invalid states', () => {
  const start = 1_700_000_000_000

  assert.equal(formatCacheSpeedEta(null, start + 5000), null)
  assert.equal(formatCacheSpeedEta(undefined, start + 5000), null)

  // Short elapsed (< 1s) and invalid startedAt/nowMs return null
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 100, processed: 10, cached: 10, failed: 0, startedAt: start },
      start + 999,
    ),
    null,
  )
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 100, processed: 10, cached: 10, failed: 0, startedAt: 0 },
      start + 5000,
    ),
    null,
  )
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 100, processed: 10, cached: 10, failed: 0, startedAt: start + 2000 },
      start + 1000,
    ),
    null,
  )

  // Skipped-only instant chapters must not report fake throughput
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 500, processed: 200, cached: 0, failed: 0, startedAt: start },
      start + 1500,
    ),
    null,
  )

  // Completed / non-running / zero-total jobs return null
  assert.equal(
    formatCacheSpeedEta(
      { running: false, total: 100, processed: 50, cached: 40, failed: 10, startedAt: start },
      start + 10_000,
    ),
    null,
  )
  assert.equal(
    formatCacheSpeedEta(
      {
        running: true,
        total: 100,
        processed: 50,
        cached: 40,
        failed: 10,
        startedAt: start,
        finishedAt: start + 9000,
      },
      start + 10_000,
    ),
    null,
  )
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 100, processed: 100, cached: 90, failed: 10, startedAt: start },
      start + 10_000,
    ),
    null,
  )
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 0, processed: 0, cached: 5, failed: 0, startedAt: start },
      start + 10_000,
    ),
    null,
  )

  // Normal progress in seconds (cached + failed counts, skipped excluded from numerator)
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 100, processed: 60, cached: 8, failed: 2, startedAt: start },
      start + 10_000,
    ),
    '1.0 章/秒 · 预计剩余 40 秒',
  )

  // Minutes + seconds formatting matching 3.2 ch/s -> 730s = 12 分 10 秒
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 2368, processed: 32, cached: 30, failed: 2, startedAt: start },
      start + 10_000,
    ),
    '3.2 章/秒 · 预计剩余 12 分 10 秒',
  )

  // Exact minutes omit zero seconds
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 140, processed: 20, cached: 20, failed: 0, startedAt: start },
      start + 20_000,
    ),
    '1.0 章/秒 · 预计剩余 2 分',
  )

  // Slow throughput switches to 章/分 and hours/minutes ETA
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 200, processed: 2, cached: 2, failed: 0, startedAt: start },
      start + 40_000,
    ),
    '3.0 章/分 · 预计剩余 1 小时 6 分',
  )
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 61, processed: 1, cached: 1, failed: 0, startedAt: start },
      start + 60_000,
    ),
    '1.0 章/分 · 预计剩余 1 小时',
  )

  // Negative/NaN counts are sanitized to 0
  assert.equal(
    formatCacheSpeedEta(
      { running: true, total: 100, processed: 10, cached: Number.NaN, failed: -5, startedAt: start },
      start + 10_000,
    ),
    null,
  )
})

test('formatCooldownHint formats rate-limit flag and rounds remaining cooldown seconds upward', () => {
  assert.equal(formatCooldownHint(null), null)
  assert.equal(formatCooldownHint(undefined), null)
  assert.equal(formatCooldownHint({}), null)
  assert.equal(formatCooldownHint({ rateLimited: false, cooldownRemainingMs: 0 }), null)
  assert.equal(formatCooldownHint({ rateLimited: false, cooldownRemainingMs: -500 }), null)
  assert.equal(formatCooldownHint({ rateLimited: false, cooldownRemainingMs: Number.NaN }), null)

  assert.equal(
    formatCooldownHint({ rateLimited: true }),
    '触发源站限流，已自动降速冷却',
  )
  assert.equal(
    formatCooldownHint({ rateLimited: true, cooldownRemainingMs: 0 }),
    '触发源站限流，已自动降速冷却',
  )
  assert.equal(
    formatCooldownHint({ rateLimited: true, cooldownRemainingMs: 7200 }),
    '触发源站限流，已自动降速冷却（剩余 8s）',
  )
  assert.equal(
    formatCooldownHint({ rateLimited: false, cooldownRemainingMs: 1 }),
    '触发源站限流，已自动降速冷却（剩余 1s）',
  )
  assert.equal(
    formatCooldownHint({ rateLimited: false, cooldownRemainingMs: 8000 }),
    '触发源站限流，已自动降速冷却（剩余 8s）',
  )
})

test('reader font presets preserve legacy ids, include all new presets, and fall back safely', () => {
  assert.deepEqual(
    [...READER_FONT_IDS],
    ['default', 'serif', 'kaiti', 'fangsong', 'sans', 'yuanti', 'mono', 'wenkai', 'custom'],
  )
  assert.equal(READER_FONT_OPTIONS.length, 9)

  // Legacy values stay 100% valid
  for (const legacy of ['serif', 'sans', 'mono'] as const) {
    assert.equal(isValidReaderFontFamily(legacy), true)
    assert.equal(normalizeReaderFontFamily(legacy), legacy)
  }

  // New presets are valid and map to non-empty CSS stacks
  for (const id of ['default', 'kaiti', 'fangsong', 'yuanti', 'wenkai', 'custom'] as const) {
    assert.equal(isValidReaderFontFamily(id), true)
    assert.equal(normalizeReaderFontFamily(id), id)
    assert.ok(FONT_FAMILY_CSS[id].length > 0)
  }
  assert.ok(FONT_FAMILY_CSS.wenkai.includes('LXGW WenKai'))
  assert.ok(FONT_FAMILY_CSS.custom.includes('OR-Custom-Font'))
  assert.ok(FONT_FAMILY_CSS.default.includes('system-ui'))
  assert.ok(FONT_FAMILY_CSS.kaiti.includes('Kaiti SC'))
  assert.ok(FONT_FAMILY_CSS.fangsong.includes('STFangsong'))
  assert.ok(FONT_FAMILY_CSS.yuanti.includes('Yuanti SC'))

  // Invalid values fall back to serif
  for (const bad of ['comic', 'SERIF', '', null, undefined, 123, 'serif;color:red']) {
    assert.equal(isValidReaderFontFamily(bad), false)
    assert.equal(normalizeReaderFontFamily(bad), 'serif')
    assert.equal(normalizeReaderFontFamily(bad, 'default'), 'default')
  }
})

test('customFontStore validates woff2/woff/otf/ttf magic bytes, empty input, and 30 MiB size cap', () => {
  const woff2 = new Uint8Array([0x77, 0x4f, 0x46, 0x32, 0x00, 0x01])
  const woff = new Uint8Array([0x77, 0x4f, 0x46, 0x46, 0x00, 0x01])
  const otf = new Uint8Array([0x4f, 0x54, 0x54, 0x4f, 0x00, 0x01])
  const ttfWin = new Uint8Array([0x00, 0x01, 0x00, 0x00, 0x00, 0x0c])
  const ttfTrue = new Uint8Array([0x74, 0x72, 0x75, 0x65, 0x00, 0x0c])
  const ttfTyp1 = new Uint8Array([0x74, 0x79, 0x70, 0x31, 0x00, 0x0c])
  const invalid = new Uint8Array([0x3c, 0x68, 0x74, 0x6d]) // "<htm"
  const tooShort = new Uint8Array([0x77, 0x4f])

  assert.equal(detectFontFormat(woff2), 'woff2')
  assert.equal(detectFontFormat(woff), 'woff')
  assert.equal(detectFontFormat(otf), 'otf')
  assert.equal(detectFontFormat(ttfWin), 'ttf')
  assert.equal(detectFontFormat(ttfTrue), 'ttf')
  assert.equal(detectFontFormat(ttfTyp1), 'ttf')
  assert.equal(detectFontFormat(invalid), null)
  assert.equal(detectFontFormat(tooShort), null)

  assert.deepEqual(validateCustomFontBytes(woff2), { ok: true, format: 'woff2', size: 6 })
  assert.deepEqual(validateCustomFontBytes(woff), { ok: true, format: 'woff', size: 6 })
  assert.deepEqual(validateCustomFontBytes(otf), { ok: true, format: 'otf', size: 6 })
  assert.deepEqual(validateCustomFontBytes(ttfWin), { ok: true, format: 'ttf', size: 6 })
  assert.deepEqual(validateCustomFontBytes(ttfTrue), { ok: true, format: 'ttf', size: 6 })
  assert.deepEqual(validateCustomFontBytes(ttfTyp1), { ok: true, format: 'ttf', size: 6 })

  const emptyRes = validateCustomFontBytes(new Uint8Array(0))
  assert.equal(emptyRes.ok, false)

  const invalidRes = validateCustomFontBytes(invalid)
  assert.equal(invalidRes.ok, false)

  const shortRes = validateCustomFontBytes(tooShort)
  assert.equal(shortRes.ok, false)

  const oversizedDeclared = validateCustomFontBytes(woff2, CUSTOM_FONT_MAX_BYTES + 1)
  assert.equal(oversizedDeclared.ok, false)
  if (!oversizedDeclared.ok) {
    assert.ok(oversizedDeclared.error.includes('30 MB'))
  }

  const exactMax = validateCustomFontBytes(woff2, CUSTOM_FONT_MAX_BYTES)
  assert.deepEqual(exactMax, { ok: true, format: 'woff2', size: CUSTOM_FONT_MAX_BYTES })

  assert.equal(formatFontFormatLabel('woff2'), 'WOFF2')
  assert.equal(sanitizeFontFileName('dir/sub\\My\u0000Font.woff2'), 'dir sub MyFont.woff2')
  assert.equal(sanitizeFontFileName('   '), '自定义字体')
})

test('computeCacheRangePreview shows wrap-around priority hint for ALL_UNCACHED when startIndex > 0', () => {
  assert.deepEqual(
    computeCacheRangePreview({
      mode: 'ALL_UNCACHED',
      startIndex: 0,
      totalCount: 500,
      cachedCount: 120,
    }),
    {
      startIndex: 0,
      endIndex: 500,
      plannedCount: 380,
      label: '全部未缓存（约 380 章）',
    },
  )

  assert.deepEqual(
    computeCacheRangePreview({
      mode: 'ALL_UNCACHED',
      startIndex: 99,
      totalCount: 500,
      cachedCount: 120,
    }),
    {
      startIndex: 99,
      endIndex: 500,
      plannedCount: 380,
      label: '优先从第 100 章往后，再补齐前面（约 380 章）',
    },
  )

  assert.deepEqual(
    computeCacheRangePreview({
      mode: 'ALL_UNCACHED',
      startIndex: 99,
      totalCount: 50,
      cachedCount: 10,
    }),
    {
      startIndex: 49,
      endIndex: 50,
      plannedCount: 40,
      label: '优先从第 50 章往后，再补齐前面（约 40 章）',
    },
  )

  assert.deepEqual(
    computeCacheRangePreview({
      mode: 'ALL_UNCACHED',
      startIndex: 99,
      totalCount: 0,
      cachedCount: 0,
    }),
    {
      startIndex: 99,
      endIndex: 0,
      plannedCount: 0,
      label: '优先从第 100 章往后，再补齐前面',
    },
  )
})

test('validateChangePassword enforces non-empty current, 8..128 length, difference, and confirmation match', () => {
  assert.equal(PASSWORD_MIN_LENGTH, 8)
  assert.equal(PASSWORD_MAX_LENGTH, 128)

  // Empty current password
  assert.equal(validateChangePassword('', 'newpass123', 'newpass123'), '请输入当前密码')

  // Too short new password (0 and 7 chars)
  assert.equal(validateChangePassword('oldpass123', '', ''), '新密码长度至少为 8 位')
  assert.equal(validateChangePassword('oldpass123', '1234567', '1234567'), '新密码长度至少为 8 位')

  // Too long new password (129 chars)
  const tooLong = 'a'.repeat(129)
  assert.equal(validateChangePassword('oldpass123', tooLong, tooLong), '新密码长度不能超过 128 位')

  // Same as current password
  assert.equal(validateChangePassword('oldpass123', 'oldpass123', 'oldpass123'), '新密码不能与当前密码相同')

  // Confirmation mismatch
  assert.equal(validateChangePassword('oldpass123', 'newpass123', 'newpass124'), '两次输入的新密码不一致')
  assert.equal(validateChangePassword('oldpass123', 'newpass123', ''), '两次输入的新密码不一致')

  // Valid boundary and typical cases
  assert.equal(validateChangePassword('oldpass123', '12345678', '12345678'), null)
  const maxValid = 'b'.repeat(128)
  assert.equal(validateChangePassword('oldpass123', maxValid, maxValid), null)
  assert.equal(validateChangePassword('oldpass123', 'Str0ng!密码#2026', 'Str0ng!密码#2026'), null)
})

test('normalizeRouteSearchQuery trims strings, picks first non-blank array entry, and strips control chars', () => {
  assert.equal(normalizeRouteSearchQuery('  诡秘之主  '), '诡秘之主')
  assert.equal(normalizeRouteSearchQuery('三体\u0000\r\n'), '三体')
  assert.equal(normalizeRouteSearchQuery(['', '   ', ' 凡人修仙传 ', '其他']), '凡人修仙传')
  assert.equal(normalizeRouteSearchQuery([null, '  雪中悍刀行  ']), '雪中悍刀行')
  assert.equal(normalizeRouteSearchQuery(['', '   ']), '')
  assert.equal(normalizeRouteSearchQuery('   '), '')
  assert.equal(normalizeRouteSearchQuery(''), '')
  assert.equal(normalizeRouteSearchQuery(null), '')
  assert.equal(normalizeRouteSearchQuery(undefined), '')
  assert.equal(normalizeRouteSearchQuery(42), '')
})

test('formatSourceScopeLabel maps PUBLIC and PRIVATE to friendly Chinese labels safely', () => {
  assert.equal(formatSourceScopeLabel('PUBLIC'), '公共源')
  assert.equal(formatSourceScopeLabel('PRIVATE'), '私有源')
  assert.equal(formatSourceScopeLabel('  public  '), '公共源')
  assert.equal(formatSourceScopeLabel('private'), '私有源')
  assert.equal(formatSourceScopeLabel(''), '')
  assert.equal(formatSourceScopeLabel('   '), '')
  assert.equal(formatSourceScopeLabel(null), '')
  assert.equal(formatSourceScopeLabel(undefined), '')
  assert.equal(formatSourceScopeLabel('CUSTOM'), 'CUSTOM')
})

test('shouldShowMobileBottomNav hides on login, reader, and unauthenticated states', () => {
  assert.equal(shouldShowMobileBottomNav('/bookshelf', false), false)
  assert.equal(shouldShowMobileBottomNav('/sources', false), false)
  assert.equal(shouldShowMobileBottomNav('/login', true), false)
  assert.equal(shouldShowMobileBottomNav('/login?redirect=/bookshelf', true), false)
  assert.equal(shouldShowMobileBottomNav('/login/', true), false)
  assert.equal(shouldShowMobileBottomNav('/read/42', true), false)
  assert.equal(shouldShowMobileBottomNav('/read/42?type=ONLINE', true), false)
  assert.equal(shouldShowMobileBottomNav('/read', true), false)
  assert.equal(shouldShowMobileBottomNav('/READ/99#top', true), false)

  assert.equal(shouldShowMobileBottomNav('/', true), true)
  assert.equal(shouldShowMobileBottomNav('/bookshelf', true), true)
  assert.equal(shouldShowMobileBottomNav('/sources?q=三体', true), true)
  assert.equal(shouldShowMobileBottomNav('/local-upload', true), true)
  assert.equal(shouldShowMobileBottomNav('/settings', true), true)
  assert.equal(shouldShowMobileBottomNav('/admin', true), true)
  assert.equal(shouldShowMobileBottomNav('/bookshelf/', true), true)
})

test('resolveThemeColor matches reader paper/dark background and app shell theme safely', () => {
  assert.equal(
    resolveThemeColor({ uiTheme: 'light', prefersDark: true }),
    LIGHT_APP_THEME_COLOR,
  )
  assert.equal(
    resolveThemeColor({ uiTheme: 'dark', prefersDark: false }),
    DARK_APP_THEME_COLOR,
  )
  assert.equal(
    resolveThemeColor({ uiTheme: 'system', prefersDark: false }),
    LIGHT_APP_THEME_COLOR,
  )
  assert.equal(
    resolveThemeColor({ uiTheme: 'system', prefersDark: true }),
    DARK_APP_THEME_COLOR,
  )
  assert.equal(
    resolveThemeColor({
      uiTheme: 'dark',
      prefersDark: true,
      isReaderRoute: true,
      readerBg: '#F5ECD7',
    }),
    '#f5ecd7',
  )
  assert.equal(
    resolveThemeColor({
      uiTheme: 'light',
      prefersDark: false,
      isReaderRoute: true,
      readerBg: '#000000',
    }),
    '#000000',
  )
  assert.equal(
    resolveThemeColor({
      uiTheme: 'light',
      prefersDark: false,
      isReaderRoute: true,
      readerBg: 'javascript:alert(1)',
    }),
    LIGHT_APP_THEME_COLOR,
  )
  assert.equal(
    resolveThemeColor({
      uiTheme: 'system',
      prefersDark: true,
      isReaderRoute: false,
      readerBg: '#f5ecd7',
    }),
    DARK_APP_THEME_COLOR,
  )
})

test('computePagedInnerWidth, computeEpubMargin, and detectSwipeDirection behave safely on mobile viewports', () => {
  // Accounts for actual safe-area horizontal padding instead of hardcoded 32px
  assert.equal(computePagedInnerWidth(390, 28, 760), 362)
  assert.equal(computePagedInnerWidth(667, 116, 760), 551)
  assert.equal(computePagedInnerWidth(1280, 32, 760), 760)
  assert.equal(computePagedInnerWidth(200, 40, 760, 220), 160)
  assert.equal(computePagedInnerWidth(0, 32, 760, 220), 220)

  assert.equal(computeEpubMargin(360), 20)
  assert.equal(computeEpubMargin(640), 20)
  assert.equal(computeEpubMargin(720), 32)
  assert.equal(computeEpubMargin(1024), 44)
  assert.equal(computeEpubMargin(0), 44)

  // Clear horizontal swipes trigger left/right page turns
  assert.equal(detectSwipeDirection(-80, 12, 220), 'left')
  assert.equal(detectSwipeDirection(96, -15, 250), 'right')
  // Short taps, vertical scrolls, diagonal drags, and slow drags are ignored
  assert.equal(detectSwipeDirection(-20, 4, 150), null)
  assert.equal(detectSwipeDirection(-60, 70, 200), null)
  assert.equal(detectSwipeDirection(-80, 10, 900), null)
  assert.equal(detectSwipeDirection(Number.NaN, 0, 200), null)
  assert.equal(detectSwipeDirection(-80, 10, -5), null)
})
