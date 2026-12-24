package com.shomer.email.notify

import android.content.Context
import android.content.SharedPreferences
import com.shomer.email.R
import com.shomer.email.mail.ConnectionFailure

/** Persist only structured outcomes and timestamps, not server text or mail data. */
internal object MailCheckStatus {
    enum class Outcome(val label: Int) {
        NEVER(R.string.mailcheck_never), READY(R.string.mailcheck_ready),
        NO_NEW(R.string.mailcheck_no_new), NEW(R.string.mailcheck_new),
        CATCHING_UP(R.string.mailcheck_catching_up), SIGN_IN(R.string.mailcheck_sign_in),
        SECURITY(R.string.mailcheck_security), NETWORK(R.string.mailcheck_network),
        INBOX(R.string.mailcheck_inbox), SERVER(R.string.mailcheck_server),
        LOCAL(R.string.mailcheck_local), DISABLED(R.string.mailcheck_disabled),
        UNAVAILABLE(R.string.mailcheck_unavailable)
    }
    data class Snapshot(val outcome: Outcome, val lastSuccess: Long, val lastAttempt: Long) {
        fun visible(enabled: Boolean, available: Boolean): Outcome = when {
            !enabled -> Outcome.DISABLED
            !available -> Outcome.UNAVAILABLE
            else -> outcome
        }
    }

    fun state(ctx: Context) = ctx.getSharedPreferences("notify_state", Context.MODE_PRIVATE)
    private fun outcomeKey(id: String) = "checkOutcome_$id"
    private fun successKey(id: String) = "checkSuccess_$id"
    private fun attemptKey(id: String) = "checkAttempt_$id"

    fun read(ctx: Context, id: String): Snapshot {
        val prefs = state(ctx)
        val outcome = prefs.getString(outcomeKey(id), null)?.let {
            runCatching { Outcome.valueOf(it) }.getOrNull()
        } ?: Outcome.NEVER
        return Snapshot(outcome, prefs.getLong(successKey(id), 0), prefs.getLong(attemptKey(id), 0))
    }

    fun SharedPreferences.Editor.success(id: String, now: Long, outcome: Outcome): SharedPreferences.Editor =
        putLong(successKey(id), now).putLong(attemptKey(id), now).putString(outcomeKey(id), outcome.name)

    fun SharedPreferences.Editor.failedWrite(id: String, now: Long, previousSuccess: Long): SharedPreferences.Editor {
        if (previousSuccess > 0) putLong(successKey(id), previousSuccess) else remove(successKey(id))
        return putLong(attemptKey(id), now).putString(outcomeKey(id), Outcome.LOCAL.name)
    }

    fun failed(ctx: Context, id: String, now: Long, outcome: Outcome) {
        state(ctx).edit().putLong(attemptKey(id), now).putString(outcomeKey(id), outcome.name).commit()
    }

    fun forget(ctx: Context, id: String, pendingKey: String? = null) {
        val edit = state(ctx).edit().remove(attemptKey(id)).remove(successKey(id)).remove(outcomeKey(id))
            .remove("lastUid_$id").remove("uidValidity_$id")
            .remove("inboxShown_$id").remove("inboxShownValidity_$id")
        if (pendingKey != null) edit.remove(pendingKey)
        check(edit.commit()) { "Couldn't clear local mail check state" }
    }

    fun exception(error: Throwable): Outcome = when (ConnectionFailure.from(error)) {
        ConnectionFailure.SIGN_IN -> Outcome.SIGN_IN
        ConnectionFailure.SECURITY -> Outcome.SECURITY
        ConnectionFailure.NETWORK -> Outcome.NETWORK
        ConnectionFailure.INBOX -> Outcome.INBOX
        ConnectionFailure.SERVER -> Outcome.SERVER
    }
}
