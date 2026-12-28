package com.shomer.email.notify

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * An exact bounded summary of arrivals that were unread at discovery and have
 * not been acknowledged in the shade. This is not the live unread count. IMAP cursors make discovery unique; ordinals make partial
 * acknowledgement exact while retaining only the latest five preview UIDs.
 */
internal data class PendingMailNotice(
    val validity: Long,
    val epoch: String,
    val deliveredThrough: Long = 0,
    val acknowledgedThrough: Long = 0,
    val previews: List<Long> = emptyList()
) {
    val count: Long get() = deliveredThrough - acknowledgedThrough

    fun add(uids: Collection<Long>): PendingMailNotice {
        val unique = uids.asSequence().distinct().sorted().toList()
        return copy(deliveredThrough = deliveredThrough + unique.size,
            previews = (previews + unique).takeLast(PREVIEW_LIMIT))
    }

    fun acknowledge(epoch: String, through: Long): PendingMailNotice {
        if (epoch != this.epoch || through !in (acknowledgedThrough + 1)..deliveredThrough) return this
        val oldestPreviewOrdinal = deliveredThrough - previews.size + 1
        val retained = previews.filterIndexed { i, _ -> oldestPreviewOrdinal + i > through }
        return copy(acknowledgedThrough = through, previews = retained)
    }

    /** The retained five UIDs map back to exact arrival ordinals. */
    fun acknowledgeRendered(newestUid: Long): PendingMailNotice {
        val index = previews.indexOfLast { it <= newestUid }
        if (index < 0) return this
        val through = deliveredThrough - previews.size + index + 1
        return acknowledge(epoch, through)
    }

    fun encode(): String = JSONObject().put("validity", validity).put("epoch", epoch)
        .put("delivered", deliveredThrough).put("acknowledged", acknowledgedThrough)
        .put("previews", JSONArray(previews)).toString()

    companion object {
        const val PREVIEW_LIMIT = 5
        fun empty(validity: Long) = PendingMailNotice(validity, UUID.randomUUID().toString())

        fun decode(raw: String?): PendingMailNotice? {
            if (raw == null || raw.length > 1024) return null
            return runCatching {
                val json = JSONObject(raw)
                val validity = json.getLong("validity")
                val epoch = json.getString("epoch")
                val delivered = json.getLong("delivered")
                val acked = json.getLong("acknowledged")
                val ids = json.getJSONArray("previews")
                require(validity in 1..0xffff_ffffL && UUID.fromString(epoch).toString() == epoch)
                require(delivered in 0..0xffff_ffffL && acked in 0..delivered)
                require(ids.length().toLong() in 0..minOf((delivered - acked), PREVIEW_LIMIT.toLong()))
                val previews = List(ids.length()) { i -> ids.getLong(i) }
                require(previews.all { it in 1..0xffff_ffffL } &&
                    previews.zipWithNext().all { (before, after) -> before < after })
                PendingMailNotice(validity, epoch, delivered, acked, previews)
            }.getOrNull()
        }
    }
}
