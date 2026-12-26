package com.onlinereader.source.rule

/**
 * Thrown when a rule regex evaluation exceeds its deadline or its thread is interrupted.
 */
class RegexTimeoutException(message: String) : RuntimeException(message)

/**
 * Lightweight [CharSequence] wrapper passed to `java.util.regex.Matcher` so catastrophic
 * backtracking aborts promptly once [deadlineNanos] expires or the thread is interrupted.
 *
 * When [onDeadlineExceeded] returns a non-null [Throwable] (e.g. Rhino's uncatchable abort error
 * when the outer script deadline has elapsed), that throwable is raised directly.
 */
class InterruptibleCharSequence(
    private val delegate: CharSequence,
    private val deadlineNanos: Long,
    private val onAbort: (() -> Throwable?)? = null,
) : CharSequence {
    private var checks: Int = 0

    override val length: Int
        get() = delegate.length

    override fun get(index: Int): Char {
        checkAllowed()
        return delegate[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        checkAllowed()
        return InterruptibleCharSequence(delegate.subSequence(startIndex, endIndex), deadlineNanos, onAbort)
    }

    override fun toString(): String {
        checkAllowed()
        return delegate.toString()
    }

    private fun checkAllowed() {
        if (Thread.currentThread().isInterrupted) {
            throw (onAbort?.invoke() ?: RegexTimeoutException("Regex execution interrupted"))
        }
        if ((checks++ and CHECK_MASK) == 0 && System.nanoTime() > deadlineNanos) {
            throw (onAbort?.invoke() ?: RegexTimeoutException("Regex execution exceeded deadline"))
        }
    }

    private companion object {
        // Check System.nanoTime() on the first access and every 64 char reads thereafter.
        const val CHECK_MASK = 0x3F
    }
}
