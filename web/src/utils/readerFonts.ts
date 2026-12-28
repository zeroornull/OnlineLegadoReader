export type ReaderFontFamily =
  | 'default'
  | 'serif'
  | 'kaiti'
  | 'fangsong'
  | 'sans'
  | 'yuanti'
  | 'mono'
  | 'wenkai'
  | 'custom'

export interface ReaderFontOption {
  id: ReaderFontFamily
  label: string
  isWebFont?: boolean
  isCustom?: boolean
}

export const WENKAI_FONT_FAMILY = 'LXGW WenKai'
export const WENKAI_FONT_URL = '/fonts/lxgw-wenkai-regular.woff2'
export const CUSTOM_FONT_FAMILY = 'OR-Custom-Font'

export const FONT_FAMILY_CSS: Record<ReaderFontFamily, string> = {
  default:
    "system-ui, -apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', sans-serif",
  serif:
    "'Songti SC', 'STSong', 'SimSun', 'Noto Serif CJK SC', 'Source Han Serif SC', Georgia, serif",
  kaiti:
    "'Kaiti SC', 'STKaiti', 'KaiTi', 'AR PL UKai CN', 'Noto Serif CJK SC', serif",
  fangsong:
    "'STFangsong', 'FangSong', 'FangSong_GB2312', 'Noto Serif CJK SC', serif",
  sans:
    "'PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', 'SimHei', 'Noto Sans CJK SC', sans-serif",
  yuanti:
    "'Yuanti SC', 'STYuan', 'YouYuan', 'Microsoft YaHei UI', 'Noto Sans CJK SC', sans-serif",
  mono:
    "ui-monospace, 'SFMono-Regular', Menlo, Monaco, Consolas, 'Noto Sans Mono CJK SC', monospace",
  wenkai: "'LXGW WenKai', 'Kaiti SC', 'STKaiti', 'KaiTi', serif",
  custom: "'OR-Custom-Font', 'Songti SC', 'Microsoft YaHei', serif",
}

export const READER_FONT_OPTIONS: ReadonlyArray<ReaderFontOption> = [
  { id: 'default', label: '系统默认' },
  { id: 'serif', label: '宋体' },
  { id: 'kaiti', label: '楷体' },
  { id: 'fangsong', label: '仿宋' },
  { id: 'sans', label: '黑体' },
  { id: 'yuanti', label: '圆体' },
  { id: 'mono', label: '等宽' },
  { id: 'wenkai', label: '霞鹜文楷', isWebFont: true },
  { id: 'custom', label: '自定义', isCustom: true },
]

export const READER_FONT_IDS: ReadonlyArray<ReaderFontFamily> = READER_FONT_OPTIONS.map(
  (item) => item.id,
)

const VALID_FONT_SET = new Set<string>(READER_FONT_IDS)

export function isValidReaderFontFamily(value: unknown): value is ReaderFontFamily {
  return typeof value === 'string' && VALID_FONT_SET.has(value)
}

export function normalizeReaderFontFamily(
  value: unknown,
  fallback: ReaderFontFamily = 'serif',
): ReaderFontFamily {
  return isValidReaderFontFamily(value) ? value : fallback
}
