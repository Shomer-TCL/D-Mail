package com.shomer.email.ui

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.R
import com.shomer.email.contacts.ContactPhotos
import com.shomer.email.db.MailDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MessageAdapter(
    private val scope: CoroutineScope,
    private val onOpen: (position: Int) -> Unit,
    private val onLongPress: (position: Int) -> Unit
) : RecyclerView.Adapter<MessageAdapter.Holder>() {

    data class MessageKey(val accountId: String, val folder: String, val generation: Long, val uid: Long) {
        companion object {
            fun of(message: MailDb.CachedMessage) =
                MessageKey(message.accountId, message.folder, message.uidValidity, message.uid)
        }
    }

    private var items = emptyList<MailDb.CachedMessage>()
    private var keys = emptyList<MessageKey>()
    private var activationIds = emptyList<Long?>()
    private val activations = InboxActivationTokens<MessageKey, InboxAction<MessageKey>>()
    private val ids = mutableMapOf<MessageKey, Long>()
    private var nextId = 0L
    private val avatarDispatcher = Dispatchers.IO.limitedParallelism(2)

    init { setHasStableIds(true) }

    internal fun submit(
        list: List<MailDb.CachedMessage>,
        conversationKeys: Map<Long, MessageKey> = emptyMap(),
        conversationMembers: Map<Long, List<MessageKey>> = emptyMap(),
        scope: InboxActivationScope = InboxActivationScope.MAILBOX,
        markedRows: Set<Long> = emptySet()
    ) {
        val newKeys = list.map { conversationKeys[it.uid] ?: MessageKey.of(it) }
        val nextActivations = activations.publish(list.mapIndexed { index, row ->
            newKeys[index] to InboxAction(MessageKey.of(row), conversationMembers[row.uid].orEmpty(),
                scope, row.uid in markedRows)
        })
        if (list == items && newKeys == keys && nextActivations == activationIds) return
        // The UI receives an already-bounded window. Avoid a quadratic/reordering
        // diff on the hardware keypad thread, while keeping currently visible stable IDs.
        ids.keys.retainAll(newKeys.toSet())
        items = list
        keys = newKeys
        activationIds = nextActivations
        notifyDataSetChanged()
    }

    override fun getItemId(position: Int): Long =
        keys.getOrNull(position)?.let { ids.getOrPut(it) { nextId++ } } ?: RecyclerView.NO_ID

    fun keyAt(position: Int): MessageKey? = keys.getOrNull(position)
    fun positionFor(key: MessageKey): Int = keys.indexOf(key)

    fun getItem(position: Int): MailDb.CachedMessage? = items.getOrNull(position)

    fun uidList(): LongArray = LongArray(items.size) { items[it].uid }

    internal fun activationAt(position: Int): Long? = activationIds.getOrNull(position)

    internal fun boundActivation(holder: Holder): Long? =
        holder.activation?.takeIf { it == activationAt(holder.bindingAdapterPosition) }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        internal var activation: Long? = null
        val unreadDot: View = v.findViewById(R.id.unreadDot)
        var photoJob: Job? = null
        val avatar: ImageView = v.findViewById(R.id.avatar)
        val monogram: TextView = v.findViewById(R.id.monogram)
        val from: TextView = v.findViewById(R.id.fromText)
        val subject: TextView = v.findViewById(R.id.subjectText)
        val date: TextView = v.findViewById(R.id.dateText)
        val star: TextView = v.findViewById(R.id.starFlag)
        val attachment: TextView = v.findViewById(R.id.attachmentFlag)
        val replied: ImageView = v.findViewById(R.id.repliedFlag)
        val forwarded: ImageView = v.findViewById(R.id.forwardedFlag)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        return Holder(v)
    }

    override fun onViewRecycled(holder: Holder) {
        holder.activation = null
        holder.photoJob?.cancel()
        holder.photoJob = null
        holder.avatar.tag = null
        holder.avatar.setImageBitmap(null)
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    /** Follows the system 12/24-hour setting; shows the year once a message
     *  is more than a year old (and drops the time, which no longer matters). */
    private fun formatDate(context: android.content.Context, millis: Long): String =
        MessageDateLabel.inbox(millis, System.currentTimeMillis(), { android.text.format.DateFormat.is24HourFormat(context) })

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.activation = activationAt(position)
        val e = items[position]
        holder.from.text = e.fromName
        holder.subject.text = e.subject
        holder.date.text = formatDate(holder.itemView.context, e.dateMillis)

        // Unread must be unmistakable: dot + bold + full brightness.
        // Read rows are clearly dimmed.
        holder.unreadDot.visibility = if (e.seen) View.INVISIBLE else View.VISIBLE
        val style = if (e.seen) Typeface.NORMAL else Typeface.BOLD
        holder.from.setTypeface(null, style)
        holder.subject.setTypeface(null, style)
        // Keep read mail distinguishable without making small text too pale on
        // the warm day palette. Night keeps its previous opacity exactly.
        val light = (holder.itemView.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) != android.content.res.Configuration.UI_MODE_NIGHT_YES
        val alpha = if (e.seen) (if (light) 0.85f else 0.55f) else 1f
        holder.from.alpha = alpha
        holder.subject.alpha = alpha
        holder.date.alpha = alpha

        holder.star.visibility = if (e.flagged) View.VISIBLE else View.GONE
        holder.replied.visibility = if (e.replied) View.VISIBLE else View.GONE
        holder.forwarded.visibility = if (e.forwarded) View.VISIBLE else View.GONE
        // Indicator only: the attachment itself is never downloaded.
        holder.attachment.visibility = if (e.hasAttachment) View.VISIBLE else View.GONE

        // Avatar: local contact photo or monogram. The only image source in the app.
        holder.monogram.text = (e.fromName.trim().firstOrNull()?.uppercase() ?: "?")
        holder.monogram.visibility = View.VISIBLE
        holder.avatar.setImageBitmap(null)
        val email = e.fromEmail
        holder.avatar.tag = email
        val ctx = holder.itemView.context.applicationContext
        val boundId = getItemId(position)
        holder.photoJob?.cancel()
        holder.photoJob = scope.launch {
            val bmp = withContext(avatarDispatcher) { ContactPhotos.lookup(ctx, email) }
            if (holder.bindingAdapterPosition != RecyclerView.NO_POSITION &&
                holder.itemId == boundId && holder.avatar.tag == email && bmp != null) {
                holder.avatar.setImageBitmap(bmp)
                holder.monogram.visibility = View.GONE
            }
        }

        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION && boundActivation(holder) != null) onOpen(pos)
        }
        // Long-press (touch, or hold SELECT on a dpad) opens the actions menu.
        holder.itemView.setOnLongClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION && boundActivation(holder) != null) onLongPress(pos)
            true
        }
    }
}
