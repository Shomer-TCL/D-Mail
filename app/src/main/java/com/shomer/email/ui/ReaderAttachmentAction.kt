package com.shomer.email.ui

/** One operation at a time, and a window lost after launch may never present its result. Main thread only. */
internal class ReaderAttachmentAction {
    internal class Request {
        var foregroundClaimed = false
        @Volatile var invalidated = false
    }

    private var pending: Request? = null
    val busy: Boolean get() = pending != null

    fun begin(): Request? = if (busy) null else Request().also { pending = it }

    fun claimForeground(request: Request, isFocusedReader: Boolean): Boolean {
        if (pending !== request || request.invalidated || !isFocusedReader) return false
        request.foregroundClaimed = true
        return true
    }

    fun mayDeliver(request: Request, isFocusedReader: Boolean): Boolean =
        pending === request && request.foregroundClaimed && !request.invalidated && isFocusedReader

    /** The originating dialog briefly owns focus until it is dismissed. */
    fun windowLost() {
        pending?.takeIf { it.foregroundClaimed }?.invalidated = true
    }

    fun pause() { pending?.invalidated = true }
    fun invalidated(request: Request): Boolean = pending !== request || request.invalidated
    fun finish(request: Request) { if (pending === request) pending = null }

    companion object {
        /** No fallback to another name, type, or duplicate use of the selected part index. */
        fun <T> matchesPart(expected: T, current: List<T>, index: (T) -> Int): Boolean =
            index(expected) >= 0 && current.singleOrNull { index(it) == index(expected) } == expected
    }
}
