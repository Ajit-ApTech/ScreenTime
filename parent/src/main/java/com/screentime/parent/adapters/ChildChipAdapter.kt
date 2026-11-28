package com.screentime.parent.adapters

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.screentime.parent.R
import com.screentime.parent.models.ChildChipItem

class ChildChipAdapter(
    private val context: Context,
    children: List<ChildChipItem> = emptyList(),
    private val onChildSelect: (ChildChipItem) -> Unit
) : RecyclerView.Adapter<ChildChipAdapter.ChildChipViewHolder>() {

    private val items: MutableList<ChildChipItem> = children.toMutableList()
    private var selectedChildId: String? = if (items.isNotEmpty()) items[0].id else null

    class ChildChipViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val tvName: TextView = itemView.findViewById(R.id.tvChildName)
        val viewStatus: View = itemView.findViewById(R.id.ivOnlineStatus)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChildChipViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_child_chip, parent, false)
        return ChildChipViewHolder(view)
    }

    override fun onBindViewHolder(holder: ChildChipViewHolder, position: Int) {
        val child = items[position]
        val isSelected = selectedChildId == child.id

        holder.tvName.text = child.name

        // Online status dot
        val statusBg = if (child.isOnline) R.drawable.bg_live_dot else R.drawable.bg_pill_neutral
        holder.viewStatus.setBackgroundResource(statusBg)

        // Pill background: selected = glowing blue border/fill, unselected = frosted dark pill
        if (isSelected) {
            holder.itemView.setBackgroundResource(R.drawable.bg_glass_pill_selected)
            holder.tvName.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        } else {
            holder.itemView.setBackgroundResource(R.drawable.bg_glass_pill)
            holder.tvName.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        }

        holder.itemView.setOnClickListener {
            selectedChildId = child.id
            notifyDataSetChanged()
            onChildSelect(child)
        }
    }

    override fun getItemCount(): Int = items.size

    fun setSelectedChild(id: String) {
        selectedChildId = id
        notifyDataSetChanged()
    }

    fun updateChildren(newChildren: List<ChildChipItem>) {
        items.clear()
        items.addAll(newChildren)
        if (items.isNotEmpty() && selectedChildId == null) {
            selectedChildId = items[0].id
        }
        notifyDataSetChanged()
    }
}
