package com.shomer.email.ui

/** Main-thread state for blocking reader fetches: one active UID and one latest display target. */
internal class ReaderBodyLane {
    data class Target(val uid: Long, val token: Long)

    private var active: Target? = null
    private var wanted: Target? = null

    fun want(target: Target) { wanted = target }
    fun clear() { wanted = null }

    fun start(): Target? {
        if (active != null) return null
        return wanted?.also { active = it }
    }

    /** A visit back to the running UID may reuse the result, with the newest token. */
    fun finish(request: Target): Target? {
        if (active !== request) return null
        active = null
        return wanted?.takeIf { it.uid == request.uid }?.also { wanted = null }
    }
}
