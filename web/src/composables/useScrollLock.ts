import { onBeforeUnmount, watch, type Ref } from 'vue'

let activeLockCount = 0
let savedOverflow = ''
let savedOverscroll = ''

function acquireLock() {
  if (typeof document === 'undefined') return
  if (activeLockCount === 0) {
    savedOverflow = document.body.style.overflow
    savedOverscroll = document.body.style.overscrollBehavior
    document.body.style.overflow = 'hidden'
    document.body.style.overscrollBehavior = 'contain'
  }
  activeLockCount += 1
}

function releaseLock() {
  if (typeof document === 'undefined' || activeLockCount <= 0) return
  activeLockCount -= 1
  if (activeLockCount === 0) {
    document.body.style.overflow = savedOverflow
    document.body.style.overscrollBehavior = savedOverscroll
  }
}

/**
 * Ref-counted body scroll lock for modals, drawers, and mobile bottom sheets.
 * Always releases its lock on close or component unmount.
 */
export function useScrollLock(isOpen: Readonly<Ref<boolean>>) {
  let held = false

  function sync(locked: boolean) {
    if (locked && !held) {
      held = true
      acquireLock()
    } else if (!locked && held) {
      held = false
      releaseLock()
    }
  }

  watch(isOpen, (open) => sync(Boolean(open)), { immediate: true })

  onBeforeUnmount(() => {
    sync(false)
  })
}
