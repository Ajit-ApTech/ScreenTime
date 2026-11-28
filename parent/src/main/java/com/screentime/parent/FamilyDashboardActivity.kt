package com.screentime.parent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.screentime.parent.databinding.ActivityFamilyDashboardBinding
import com.screentime.parent.models.ChildChipItem

class FamilyDashboardActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFamilyDashboardBinding
    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()
    private lateinit var adapter: ChildDeviceAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFamilyDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecyclerView()
        setupListeners()
        loadFamilyData()
    }

    private fun setupRecyclerView() {
        adapter = ChildDeviceAdapter { child ->
            val intent = Intent(this, ParentDashboardActivity::class.java)
            intent.putExtra("FAMILY_ID", auth.currentUser?.uid)
            intent.putExtra("SELECTED_CHILD_ID", child.id)
            intent.putExtra("SELECTED_CHILD_NAME", child.name)
            startActivity(intent)
        }
        binding.rvChildren.layoutManager = LinearLayoutManager(this)
        binding.rvChildren.adapter = adapter
    }

    private fun setupListeners() {
        binding.btnLogout.setOnClickListener {
            auth.signOut()
            val intent = Intent(this, LoginActivity::class.java)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            startActivity(intent)
            finish()
        }

        // Tap invite code to copy to clipboard
        binding.tvInviteCode.setOnClickListener {
            val code = binding.tvInviteCode.text.toString().trim()
            if (code.isNotEmpty() && code != "------") {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("Family Invite Code", code)
                clipboard.setPrimaryClip(clip)
                Toast.makeText(this, "Invite code copied to clipboard!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadFamilyData() {
        val parentUid = auth.currentUser?.uid ?: return
        binding.progressBar.visibility = View.VISIBLE

        // 1. Load family details (Invite Code & Name)
        db.collection("families").document(parentUid)
            .get()
            .addOnSuccessListener { document ->
                if (document != null && document.exists()) {
                    val familyName = document.getString("familyName") ?: "My Family"
                    val inviteCode = document.getString("inviteCode") ?: "------"
                    binding.tvFamilyName.text = familyName
                    binding.tvInviteCode.text = inviteCode
                }
            }

        // 2. Listen to child devices in real-time
        db.collection("families").document(parentUid).collection("children")
            .addSnapshotListener { snapshots, error ->
                binding.progressBar.visibility = View.GONE
                if (error != null) {
                    binding.layoutNoChildren.visibility = View.VISIBLE
                    binding.tvNoChildren.text = "Error loading devices: ${error.message}"
                    return@addSnapshotListener
                }

                if (snapshots == null || snapshots.isEmpty) {
                    binding.layoutNoChildren.visibility = View.VISIBLE
                    binding.rvChildren.visibility = View.GONE
                } else {
                    binding.layoutNoChildren.visibility = View.GONE
                    binding.rvChildren.visibility = View.VISIBLE

                    val children = snapshots.map { doc ->
                        val name = doc.getString("childName") ?: "Unknown"
                        val lastSeen = doc.getLong("lastSeen") ?: 0L
                        val isOnline = System.currentTimeMillis() - lastSeen < 60_000L
                        ChildChipItem(id = doc.id, name = name, isOnline = isOnline, lastSeen = lastSeen)
                    }
                    adapter.submitList(children)
                }
            }
    }
}

// ── Internal Adapter ──────────────────────────────────────────────────────────

class ChildDeviceAdapter(
    private val onItemClick: (ChildChipItem) -> Unit
) : RecyclerView.Adapter<ChildDeviceAdapter.ViewHolder>() {

    private var items: List<ChildChipItem> = emptyList()

    fun submitList(newItems: List<ChildChipItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvChildName)
        val tvLastSeen: TextView = view.findViewById(R.id.tvLastSeen)
        val viewStatusDot: View = view.findViewById(R.id.viewStatusDot)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_child_device, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.tvName.text = item.name

        if (item.isOnline) {
            holder.tvLastSeen.text = "Online now"
            holder.tvLastSeen.setTextColor(ContextCompat.getColor(holder.itemView.context, R.color.status_green))
            holder.viewStatusDot.setBackgroundResource(R.drawable.bg_live_dot)
        } else {
            val lastSeenStr = formatTimeAgo(item.lastSeen)
            holder.tvLastSeen.text = "Offline · Last active $lastSeenStr"
            holder.tvLastSeen.setTextColor(ContextCompat.getColor(holder.itemView.context, R.color.text_secondary))
            holder.viewStatusDot.setBackgroundResource(R.drawable.bg_pill_neutral)
        }

        holder.itemView.setOnClickListener { onItemClick(item) }
    }

    override fun getItemCount() = items.size

    private fun formatTimeAgo(timestampMs: Long): String {
        if (timestampMs <= 0) return "never"
        val diffMs = System.currentTimeMillis() - timestampMs
        val diffSec = diffMs / 1000
        return when {
            diffSec < 60 -> "just now"
            diffSec < 3600 -> "${diffSec / 60}m ago"
            diffSec < 86400 -> "${diffSec / 3600}h ago"
            else -> "${diffSec / 86400}d ago"
        }
    }
}
