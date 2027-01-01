package com.example.vanish

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class ContactAdapter(
    private var contacts: List<Contact>,
    private val onSelectionChange: (Int) -> Unit,
    private val onContactClick: (Contact) -> Unit
) : RecyclerView.Adapter<ContactAdapter.ContactViewHolder>() {

    var isSelectionMode = false
    private val selectedIds = mutableSetOf<String>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ContactViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_contact, parent, false)
        return ContactViewHolder(view)
    }

    override fun onBindViewHolder(holder: ContactViewHolder, position: Int) {
        holder.bind(contacts[position])
    }

    override fun getItemCount() = contacts.size

    fun getSelectedContacts(): List<Contact> = contacts.filter { it.id in selectedIds }

    fun exitSelectionMode() {
        isSelectionMode = false
        selectedIds.clear()
        onSelectionChange(0)
        notifyDataSetChanged()
    }

    fun updateData(newContacts: List<Contact>) {
        this.contacts = newContacts
        // A contact that is no longer listed can't stay selected.
        if (isSelectionMode && selectedIds.retainAll(newContacts.mapTo(HashSet()) { it.id })) {
            if (selectedIds.isEmpty()) isSelectionMode = false
            onSelectionChange(selectedIds.size)
        }
        notifyDataSetChanged()
    }

    inner class ContactViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val nameTextView: TextView = itemView.findViewById(R.id.tv_contact_name)
        private val checkBox: CheckBox = itemView.findViewById(R.id.cb_contact_select)
        private val statusDot: ImageView = itemView.findViewById(R.id.iv_contact_status)
        private val chevronArrow: ImageView = itemView.findViewById(R.id.iv_chevron_right)

        fun bind(contact: Contact) {
            nameTextView.text = contact.name
            
            // Toggle visibility between Chevron and Checkbox
            checkBox.visibility = if (isSelectionMode) View.VISIBLE else View.GONE
            chevronArrow.visibility = if (isSelectionMode) View.GONE else View.VISIBLE
            
            itemView.setOnClickListener {
                if (isSelectionMode) {
                    toggleSelection(contact)
                } else {
                    onContactClick(contact)
                }
            }

            itemView.setOnLongClickListener {
                if (!isSelectionMode) {
                    isSelectionMode = true
                    toggleSelection(contact)
                    notifyDataSetChanged()
                }
                true
            }

            checkBox.isChecked = contact.id in selectedIds
        }

        private fun toggleSelection(contact: Contact) {
            if (!selectedIds.remove(contact.id)) selectedIds.add(contact.id)
            onSelectionChange(selectedIds.size)
            if (selectedIds.isEmpty()) {
                isSelectionMode = false
                notifyDataSetChanged()
            } else {
                notifyItemChanged(bindingAdapterPosition)
            }
        }
    }
}
