package com.example.vanish

import android.annotation.SuppressLint
import android.os.Build
import android.graphics.RenderEffect
import android.graphics.Shader
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import android.util.Base64
import kotlin.math.abs

/**
 * DEPRECATED: This file is a duplicate of the logic in ChatActivity.
 * Use the inner ChatAdapter in ChatActivity.kt for the best experience.
 * To avoid build conflicts, this class is being stubbed or can be deleted.
 */
class ChatAdapter(
    private val messages: MutableList<Message>,
    private var contact: Contact?
) : RecyclerView.Adapter<ChatAdapter.MessageViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder = TODO()
    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) = TODO()
    override fun getItemCount() = 0

    inner class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView)
}
