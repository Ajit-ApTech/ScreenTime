package com.screentime.parent.adapters

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.screentime.parent.R
import com.screentime.parent.models.MessageRecord
import java.text.SimpleDateFormat
import java.util.*

class MessageAdapter(
    private val context: Context,
    messages: List<MessageRecord> = emptyList()
) : RecyclerView.Adapter<MessageAdapter.MessageViewHolder>() {

    private val items: MutableList<MessageRecord> = messages.toMutableList()
    private val timeSdf = SimpleDateFormat("h:mm a", Locale.getDefault())

    class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val ivMessageIcon: ImageView = itemView.findViewById(R.id.ivMessageIcon)
        val tvContactName: TextView = itemView.findViewById(R.id.tvContactName)
        val tvMessageType: TextView = itemView.findViewById(R.id.tvMessageType)
        val tvTime: TextView = itemView.findViewById(R.id.tvTime)
        val tvMessageLength: TextView = itemView.findViewById(R.id.tvMessageLength)
        val tvMessageBody: TextView = itemView.findViewById(R.id.tvMessageBody)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        return MessageViewHolder(view)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        val message = items[position]

        val (iconColor, typeText, badgeBg) = if (message.isDeleted) {
            Triple(R.color.status_red, "DELETED", R.drawable.bg_pill_red)
        } else {
            when (message.type.lowercase()) {
                "received" -> Triple(R.color.blue_500, "Received", R.drawable.bg_pill_neutral)
                "sent" -> Triple(R.color.green_500, "Sent", R.drawable.bg_pill_green)
                else -> Triple(R.color.text_tertiary, "Unknown", R.drawable.bg_pill_neutral)
            }
        }

        holder.ivMessageIcon.setColorFilter(ContextCompat.getColor(context, iconColor))
        val hasSavedName = message.contactName.isNotBlank() &&
            message.contactName != "Unknown" &&
            message.contactName != message.phoneNumber
        val timeStr = if (message.timestamp > 0) timeSdf.format(Date(message.timestamp)) else "--"

        holder.tvContactName.text = if (hasSavedName) message.contactName else message.phoneNumber.ifBlank { "Unknown" }
        holder.tvMessageType.text = typeText
        holder.tvMessageType.setBackgroundResource(badgeBg)
        holder.tvTime.text = if (hasSavedName && message.phoneNumber.isNotBlank()) {
            "${message.phoneNumber} • $timeStr"
        } else {
            timeStr
        }
        holder.tvMessageLength.text = "${message.messageLength} chars"

        if (message.body.isNotBlank()) {
            holder.tvMessageBody.visibility = View.VISIBLE
            holder.tvMessageBody.text = message.body
        } else {
            holder.tvMessageBody.visibility = View.GONE
        }
    }

    override fun getItemCount(): Int = items.size

    fun submitList(newMessages: List<MessageRecord>) {
        items.clear()
        items.addAll(newMessages)
        notifyDataSetChanged()
    }
}
