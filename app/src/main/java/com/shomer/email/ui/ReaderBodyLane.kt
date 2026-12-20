package com.shomer.email.ui

/** Main-thread lane for blocking reader fetches. Only the latest display target
 * may consume a result, including one that completed while the reader was paused. */
internal class ReaderBodyLane<T> {
    data class Target(val uid: Long, val token: Long)
    data class Completion<T>(val target: Target, val result: T)

    private var active: Target? = null
    private var wanted: Target? = null
    private var completed: Completion<T>? = null

    fun want(target: Target) {
        if (wanted == target) return
        wanted = target
        completed = null
    }

    /** Navigation/cached display clears the target, not the still-blocking socket. */
    fun clear() {
        wanted = null
        completed = null
    }

    fun start(): Target? {
        if (active != null || completed != null) return null
        return wanted?.also { active = it }
    }

    /** A visit back to the running UID may reuse its result with the newest token. */
    fun finish(request: Target, result: T) {
        if (active !== request) return
        active = null
        val target = wanted?.takeIf { it.uid == request.uid } ?: return
        completed = Completion(target, result)
    }

    /** Called only after the blocking call actually exits, including cancellation. */
    fun abandon(request: Target) {
        if (active === request) active = null
    }

    fun take(target: Target): Completion<T>? {
        val result = completed?.takeIf { it.target == target && wanted == target } ?: return null
        clear()
        return result
    }
}
