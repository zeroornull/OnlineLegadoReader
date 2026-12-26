import assert from 'node:assert/strict'
import test from 'node:test'
import { SseParser } from '../src/api/sse.ts'
import {
  buildChapterCacheKey,
  chapterCache,
  selectEvictionKeys,
} from '../src/services/chapterCache.ts'
import {
  formatPct,
  formatSize,
  parseSourceImportJson,
  sanitizeImageUrl,
  splitParagraphs,
} from '../src/utils/format.ts'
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
})
