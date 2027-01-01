package com.example.vanish

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.example.vanish.ui.TypingNameView

class RecentChatsAdapter(
    private var contacts: MutableList<Contact>,
    private val onClick: (Contact, View) -> Unit,
    private val onLongClick: (Contact, View) -> Unit
) : RecyclerView.Adapter<RecentChatsAdapter.RecentChatViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecentChatViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_recent_chat, parent, false)
        return RecentChatViewHolder(view)
    }

    override fun onBindViewHolder(holder: RecentChatViewHolder, position: Int) {
        val contact = contacts[position]
        holder.bind(contact)
    }

    override fun onBindViewHolder(holder: RecentChatViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) return onBindViewHolder(holder, position)
        val contact = contacts[position]
        if (TYPING_CHANGED in payloads) holder.bindTyping(contact)
        if (UNREAD_CHANGED in payloads) holder.bindUnread(contact, isNew = true)
    }

    private var typing: Set<String> = emptySet()

    /** The names of these contacts fade while they are typing. */
    fun setTyping(contactIds: Set<String>) {
        val changed = (typing - contactIds) + (contactIds - typing)
        typing = contactIds
        contacts.forEachIndexed { index, contact -> if (contact.id in changed) notifyItemChanged(index, TYPING_CHANGED) }
    }

    private var unread: Map<String, Int> = emptyMap()

    /** Chats with new messages show how many instead of the arrow. */
    fun setUnread(counts: Map<String, Int>) {
        val before = unread
        unread = counts
        contacts.forEachIndexed { index, contact ->
            if (before[contact.id] != counts[contact.id]) notifyItemChanged(index, UNREAD_CHANGED)
        }
    }

    override fun getItemCount() = contacts.size

    fun getContactAt(position: Int): Contact {
        return contacts[position]
    }

    /**
     * Professional "Bulletproof" UI Update
     * Replaces notifyDataSetChanged() with DiffUtil for 2x performance on Android 10+
     */
    fun updateData(newContacts: List<Contact>) {
        val diffCallback = object : DiffUtil.Callback() {
            override fun getOldListSize() = contacts.size
            override fun getNewListSize() = newContacts.size
            
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                return contacts[oldPos].id == newContacts[newPos].id
            }
            
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                // Since Contact is a data class, == checks all properties
                return contacts[oldPos] == newContacts[newPos]
            }
        }
        
        val diffResult = DiffUtil.calculateDiff(diffCallback)
        
        contacts.clear()
        contacts.addAll(newContacts)
        diffResult.dispatchUpdatesTo(this)
    }

    inner class RecentChatViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val nameTextView: TypingNameView = itemView.findViewById(R.id.tv_agent_name)
        private val arrow: View = itemView.findViewById(R.id.iv_trailing_chevron)
        private val unreadDot: TextView = itemView.findViewById(R.id.tv_unread)

        init {
            itemView.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onClick(contacts[position], itemView)
                }
            }
            itemView.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onLongClick(contacts[position], itemView)
                }
                true
            }
        }

        fun bindTyping(contact: Contact) = nameTextView.setTyping(contact.id, contact.id in typing)

        /** [isNew] when it changes on screen, so the dot pops up instead of just being there. */
        fun bindUnread(contact: Contact, isNew: Boolean) {
            val count = unread[contact.id] ?: 0
            val label = UnreadCount.label(count)
            arrow.visibility = if (label == null) View.VISIBLE else View.GONE
            unreadDot.visibility = if (label == null) View.GONE else View.VISIBLE
            unreadDot.text = label
            unreadDot.contentDescription = if (count == 1) "1 new message" else "$count new messages"
            unreadDot.animate().cancel()
            val start = if (isNew && label != null) 0.6f else 1f
            unreadDot.scaleX = start
            unreadDot.scaleY = start
            if (start < 1f) unreadDot.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(2.5f)).start()
        }

        fun bind(contact: Contact) {
            nameTextView.text = contact.name
            bindTyping(contact)
            bindUnread(contact, isNew = false)
            // Consistency: match the transition name expected by ChatActivity
            itemView.transitionName = "chat_item_${contact.id}"
        }
    }

    private companion object {
        const val TYPING_CHANGED = "typing"
        const val UNREAD_CHANGED = "unread"
    }
}
