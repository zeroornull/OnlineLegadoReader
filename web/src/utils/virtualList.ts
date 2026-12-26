export interface VirtualWindow {
  startIndex: number
  endIndex: number
  offsetTop: number
  totalHeight: number
}

/**
 * Computes the visible slice for a fixed-height virtual list.
 * Keeps DOM node count bounded even with 10,000+ chapters.
 */
export function computeVirtualWindow(params: {
  totalCount: number
  itemHeight: number
  viewportHeight: number
  scrollTop: number
  overscan?: number
}): VirtualWindow {
  const totalCount = Math.max(0, Math.floor(params.totalCount))
  const itemHeight = Math.max(1, params.itemHeight)
  const viewportHeight = Math.max(0, params.viewportHeight)
  const overscan = Math.max(0, params.overscan ?? 8)

  if (totalCount === 0) {
    return { startIndex: 0, endIndex: 0, offsetTop: 0, totalHeight: 0 }
  }

  const totalHeight = totalCount * itemHeight
  const clampedScroll = Math.max(0, Math.min(params.scrollTop, Math.max(0, totalHeight - viewportHeight)))
  const rawStart = Math.floor(clampedScroll / itemHeight)
  const visibleCount = Math.ceil(viewportHeight / itemHeight) + 1

  const startIndex = Math.max(0, rawStart - overscan)
  const endIndex = Math.min(totalCount, rawStart + visibleCount + overscan)
  const offsetTop = startIndex * itemHeight

  return {
    startIndex,
    endIndex,
    offsetTop,
    totalHeight,
  }
}

export function computeScrollTopForIndex(params: {
  targetIndex: number
  totalCount: number
  itemHeight: number
  viewportHeight: number
}): number {
  const { targetIndex, totalCount, itemHeight, viewportHeight } = params
  if (totalCount <= 0 || targetIndex <= 0) return 0
  const maxScroll = Math.max(0, totalCount * itemHeight - viewportHeight)
  const centered = targetIndex * itemHeight - Math.max(0, (viewportHeight - itemHeight) / 2)
  return Math.max(0, Math.min(maxScroll, Math.round(centered)))
}
