package com.screentime.parent

import android.app.DatePickerDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayoutMediator
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.screentime.parent.adapters.ChildChipAdapter
import com.screentime.parent.databinding.ActivityParentDashboardBinding
import com.screentime.parent.fragments.AppUsageFragment
import com.screentime.parent.fragments.CallLogFragment
import com.screentime.parent.fragments.MessageFragment
import com.screentime.parent.fragments.NotificationFragment
import com.screentime.parent.helpers.LocalHistoryStore
import com.screentime.parent.models.AppSession
import com.screentime.parent.models.AppSessionEntry
import com.screentime.parent.models.CallRecord
import com.screentime.parent.models.ChildChipItem
import com.screentime.parent.models.DeletedEvent
import com.screentime.parent.models.MessageRecord
import com.screentime.parent.models.NotificationRecord
import java.text.SimpleDateFormat
import java.util.*

class ParentDashboardActivity : AppCompatActivity() {

    private var _binding: ActivityParentDashboardBinding? = null
    private val binding get() = _binding!!

    private val db = FirebaseFirestore.getInstance()
    private val handler = Handler(Looper.getMainLooper())
    private val localHistoryStore by lazy { LocalHistoryStore(this) }

    private var familyId: String? = null
    private var selectedChildId: String? = null
    private var isSelectedChildOnline = false

    // Real-time Firestore listener registration
    private var childListenerRegistration: ListenerRegistration? = null

    // Fragment instances
    private val appUsageFragment by lazy { AppUsageFragment() }
    private val callLogFragment by lazy { CallLogFragment() }
    private val messageFragment by lazy { MessageFragment() }
    private val notificationFragment by lazy { NotificationFragment() }

    // Date Filtering State
    private val dateKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val displayDateFmt = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
    private val timeSdf = SimpleDateFormat("h:mm a", Locale.getDefault())

    private var selectedCalendar: Calendar = Calendar.getInstance()
    private var selectedDateKey: String = dateKeyFmt.format(selectedCalendar.time)

    // Cached raw data from Firestore for the selected child
    private var rawAppSessions: List<AppSession> = emptyList()
    private var rawCallLogs: List<Map<*, *>> = emptyList()
    private var rawMessages: List<Map<*, *>> = emptyList()
    private var rawNotifications: List<Map<*, *>> = emptyList()
    private var childAvailableDates: List<String> = emptyList()
    private var childDeletedCount: Int = 0
    private var pendingHistoryRequestId: String? = null

    // Last sync timestamp tracker
    private var lastSyncTime = System.currentTimeMillis()
    private val syncCounterRunnable = object : Runnable {
        override fun run() {
            if (_binding != null) {
                val elapsed = (System.currentTimeMillis() - lastSyncTime) / 1000
                binding.tvLastSync.text = when {
                    elapsed < 5 -> "Synced just now"
                    elapsed < 60 -> "Synced ${elapsed}s ago"
                    else -> "Synced ${elapsed / 60}m ago"
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    // Pulsing dot animation
    private var liveDotAlpha = 1.0f
    private val liveDotPulseRunnable = object : Runnable {
        override fun run() {
            liveDotAlpha = if (liveDotAlpha == 1.0f) 0.35f else 1.0f
            if (_binding != null) {
                binding.tvLiveStatus.alpha = liveDotAlpha
                binding.viewLiveDot.alpha = liveDotAlpha
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Note: Screenshot restriction (FLAG_SECURE) intentionally omitted
        // so parents can capture and share screen time reports freely.

        _binding = ActivityParentDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Back button
        binding.btnBack.setOnClickListener { finish() }

        // Refresh button
        binding.btnRefresh.setOnClickListener { triggerRefresh() }

        // Local Backup / Save button
        binding.btnBackup.setOnClickListener { showLocalBackupSheet() }

        // Child chip RecyclerView
        binding.rvChildSelector.layoutManager = LinearLayoutManager(
            this, LinearLayoutManager.HORIZONTAL, false
        )

        // Date filter controls
        initDateControls()

        // Setup tabs
        setupTabs()

        familyId = intent.getStringExtra("FAMILY_ID")
        val initialChildId = intent.getStringExtra("SELECTED_CHILD_ID")

        if (familyId.isNullOrEmpty()) {
            android.widget.Toast.makeText(this, "Family ID missing", android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // Start animations and counters
        handler.post(liveDotPulseRunnable)
        handler.post(syncCounterRunnable)

        // Load children from Firestore
        loadChildList(initialChildId)
    }

    private fun initDateControls() {
        updateDateDisplay()

        // Previous Day Button
        binding.btnPrevDate.setOnClickListener {
            stepDate(-1)
        }

        // Next Day Button
        binding.btnNextDate.setOnClickListener {
            stepDate(1)
        }

        // Click on date pill -> Show DatePickerDialog
        binding.layoutDateSelector.setOnClickListener {
            showDatePicker()
        }

        // Quick return to Today
        binding.btnResetToday.setOnClickListener {
            selectedCalendar = Calendar.getInstance()
            selectedDateKey = dateKeyFmt.format(selectedCalendar.time)
            updateDateDisplay()
            applyDateFilter()
        }
    }

    private fun stepDate(days: Int) {
        val testCal = selectedCalendar.clone() as Calendar
        testCal.add(Calendar.DAY_OF_YEAR, days)

        // Cannot view future dates
        val todayCal = Calendar.getInstance()
        if (testCal.after(todayCal) && !isSameDay(testCal, todayCal)) {
            return
        }

        selectedCalendar = testCal
        selectedDateKey = dateKeyFmt.format(selectedCalendar.time)
        updateDateDisplay()
        applyDateFilter()
    }

    private fun showDatePicker() {
        val year = selectedCalendar.get(Calendar.YEAR)
        val month = selectedCalendar.get(Calendar.MONTH)
        val day = selectedCalendar.get(Calendar.DAY_OF_MONTH)

        val dpd = DatePickerDialog(this, { _, selYear, selMonth, selDay ->
            selectedCalendar.set(Calendar.YEAR, selYear)
            selectedCalendar.set(Calendar.MONTH, selMonth)
            selectedCalendar.set(Calendar.DAY_OF_MONTH, selDay)
            selectedDateKey = dateKeyFmt.format(selectedCalendar.time)
            updateDateDisplay()
            applyDateFilter()
        }, year, month, day)

        // Max date is today
        dpd.datePicker.maxDate = System.currentTimeMillis()
        dpd.show()
    }

    private fun updateDateDisplay() {
        val isToday = isSelectedDateToday()
        val isYesterday = isSelectedDateYesterday()

        val dateLabel = when {
            isToday -> "Today · ${displayDateFmt.format(selectedCalendar.time)}"
            isYesterday -> "Yesterday · ${displayDateFmt.format(selectedCalendar.time)}"
            else -> displayDateFmt.format(selectedCalendar.time)
        }

        binding.tvSelectedDate.text = dateLabel
        binding.btnResetToday.visibility = if (isToday) View.GONE else View.VISIBLE

        // Disable next button if on today
        binding.btnNextDate.isEnabled = !isToday
        binding.btnNextDate.alpha = if (isToday) 0.35f else 1.0f

        // Update Hero card title
        binding.tvHeroTitle.text = if (isToday) "TOTAL SCREEN TIME · TODAY" else "TOTAL SCREEN TIME · ${dateKeyFmt.format(selectedCalendar.time)}"
    }

    private fun isSelectedDateToday(): Boolean {
        return isSameDay(selectedCalendar, Calendar.getInstance())
    }

    private fun isSelectedDateYesterday(): Boolean {
        val yest = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        return isSameDay(selectedCalendar, yest)
    }

    private fun isSameDay(c1: Calendar, c2: Calendar): Boolean {
        return c1.get(Calendar.YEAR) == c2.get(Calendar.YEAR) &&
               c1.get(Calendar.DAY_OF_YEAR) == c2.get(Calendar.DAY_OF_YEAR)
    }

    private fun setupTabs() {
        val pagerAdapter = object : FragmentStateAdapter(this) {
            override fun getItemCount() = 4
            override fun createFragment(position: Int) = when (position) {
                0    -> appUsageFragment.apply {
                    onAppClicked = { app -> showAppDetailBottomSheet(app) }
                }
                1    -> callLogFragment
                2    -> messageFragment
                3    -> notificationFragment
                else -> appUsageFragment
            }
        }
        binding.viewPager.adapter = pagerAdapter
        binding.viewPager.isUserInputEnabled = true

        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            tab.text = when (position) {
                0    -> "📱 Apps"
                1    -> "📞 Calls"
                2    -> "💬 Messages"
                3    -> "🔔 Alerts"
                else -> ""
            }
        }.attach()
    }

    private fun loadChildList(initialChildId: String?) {
        val fid = familyId ?: return
        db.collection("families").document(fid).collection("children")
            .get()
            .addOnSuccessListener { documents ->
                val children = documents.mapNotNull { doc ->
                    val name = doc.getString("childName") ?: return@mapNotNull null
                    val lastSeen = doc.getLong("lastSeen") ?: 0L
                    val isOnline = System.currentTimeMillis() - lastSeen < 60_000L
                    ChildChipItem(id = doc.id, name = name, isOnline = isOnline, lastSeen = lastSeen)
                }

                if (children.isNotEmpty()) {
                    val chipAdapter = ChildChipAdapter(this, children) { selected ->
                        updateUIForChild(selected)
                    }
                    binding.rvChildSelector.adapter = chipAdapter

                    val selectedChild = children.find { it.id == initialChildId } ?: children[0]
                    updateUIForChild(selectedChild)
                    binding.tvNoData.visibility = View.GONE
                } else {
                    binding.tvNoData.visibility = View.VISIBLE
                    binding.tvNoData.text = "No child data found in Firebase"
                }
            }
            .addOnFailureListener {
                binding.tvNoData.visibility = View.VISIBLE
                binding.tvNoData.text = "Failed to load data. Check internet connection."
            }
    }

    private fun updateUIForChild(child: ChildChipItem) {
        selectedChildId = child.id
        isSelectedChildOnline = child.isOnline

        // Remove previous listener if active
        childListenerRegistration?.remove()

        // Clear current app display
        binding.tvCurrentApp.text = "Not in use"
        binding.tvSince.text = "—"
        binding.tvTotalScreenTime.text = "0h 0m"
        updateTabTitles(0, 0, 0, 0)

        val fid = familyId ?: return
        // Real-time listener for child document
        childListenerRegistration = db.collection("families").document(fid)
            .collection("children").document(child.id)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || !snapshot.exists() || _binding == null) return@addSnapshotListener

                val lastSeen = snapshot.getLong("lastSeen") ?: 0L
                isSelectedChildOnline = System.currentTimeMillis() - lastSeen < 60_000L

                // Update current app card if today is selected
                if (isSelectedDateToday()) {
                    val currentApp = snapshot.get("currentApp") as? Map<*, *>
                    if (currentApp != null) {
                        val appName = currentApp["appName"] as? String ?: "—"
                        val startTime = (currentApp["startTime"] as? Long) ?: 0L
                        binding.tvCurrentApp.text = appName
                        val durationSecs = maxOf(0L, (System.currentTimeMillis() - startTime) / 1000)
                        binding.tvSince.text = "for ${formatDuration(durationSecs)}"
                    } else {
                        binding.tvCurrentApp.text = "Not in use"
                        binding.tvSince.text = "—"
                    }
                    binding.tvCurrentAppLabel.text = "Active App"
                    binding.tvLiveStatus.text = if (isSelectedChildOnline) "Live" else "Offline"
                    binding.viewLiveDot.visibility = View.VISIBLE
                }

                // Cache raw data lists
                @Suppress("UNCHECKED_CAST")
                val rawSessions = snapshot.get("appSessions") as? List<Map<*, *>> ?: emptyList()
                rawCallLogs = snapshot.get("callLogs") as? List<Map<*, *>> ?: emptyList()
                rawMessages = snapshot.get("messages") as? List<Map<*, *>> ?: emptyList()
                rawNotifications = snapshot.get("notifications") as? List<Map<*, *>> ?: emptyList()

                rawAppSessions = rawSessions.mapNotNull { map ->
                    @Suppress("UNCHECKED_CAST")
                    val rawEntries = map["sessions"] as? List<Map<*, *>> ?: emptyList()
                    val sessionEntries = rawEntries.map { e ->
                        AppSessionEntry(
                            startTime = (e["startTime"] as? Long) ?: 0L,
                            endTime = (e["endTime"] as? Long) ?: 0L,
                            durationSeconds = (e["durationSeconds"] as? Long) ?: 0L
                        )
                    }.sortedBy { it.startTime }

                    AppSession(
                        appName = map["appName"] as? String ?: return@mapNotNull null,
                        packageName = map["packageName"] as? String ?: "",
                        totalTimeSeconds = (map["totalTimeSeconds"] as? Long) ?: 0L,
                        date = map["date"] as? String ?: selectedDateKey,
                        lastUsedTimestamp = (map["lastUsedTimestamp"] as? Long) ?: 0L,
                        sessions = sessionEntries
                    )
                }

                // Track metadata about child's local store
                @Suppress("UNCHECKED_CAST")
                childAvailableDates = (snapshot.get("availableDates") as? List<String>) ?: emptyList()
                childDeletedCount = (snapshot.getLong("deletedCount") ?: 0L).toInt()

                // Handle on-demand history/deleted response from the child's local store
                val histResp = snapshot.get("historyResponse") as? Map<*, *>
                if (histResp != null) {
                    val respId = histResp["requestId"] as? String
                    if (!respId.isNullOrBlank() && respId == pendingHistoryRequestId) {
                        pendingHistoryRequestId = null
                        handleHistoryResponse(child.id, histResp)
                    }
                }

                lastSyncTime = System.currentTimeMillis()
                if (localHistoryStore.isAutoSaveEnabled) {
                    saveAllAvailableLocally(child.id, showToast = false)
                }
                applyDateFilter()
            }
    }

    private fun applyDateFilter() {
        if (_binding == null) return

        val filter = selectedDateKey
        val isToday = isSelectedDateToday()
        val localSnapshot = selectedChildId?.let { localHistoryStore.loadDay(it, filter) }

        // 1. Filter app sessions matching the selected date & merge with local archive
        val cloudSessions = rawAppSessions.filter { s ->
            s.date == filter ||
            (s.lastUsedTimestamp > 0 && dateKeyFmt.format(Date(s.lastUsedTimestamp)) == filter) ||
            s.sessions.any { entry -> entry.startTime > 0 && dateKeyFmt.format(Date(entry.startTime)) == filter }
        }
        val filteredSessions = mergeAppSessions(localSnapshot?.appSessions.orEmpty(), cloudSessions)

        // 2. Filter call logs & merge with local archive
        val cloudCalls = parseCallsForDate(rawCallLogs, filter)
        val filteredCalls = (localSnapshot?.callLogs.orEmpty() + cloudCalls)
            .distinctBy { "${it.timestamp}_${it.phoneNumber}_${it.type}" }
            .sortedByDescending { it.timestamp }

        // 3. Filter messages & merge with local archive
        val cloudMessages = parseMessagesForDate(rawMessages, filter)
        val filteredMessages = (localSnapshot?.messages.orEmpty() + cloudMessages)
            .distinctBy { "${it.timestamp}_${it.phoneNumber}_${it.type}" }
            .sortedByDescending { it.timestamp }

        // 4. Filter notifications & merge with local archive
        val cloudNotifications = parseNotificationsForDate(rawNotifications, filter)
        val filteredNotifications = (localSnapshot?.notifications.orEmpty() + cloudNotifications)
            .distinctBy { "${it.timestamp}_${it.appName}_${it.title}" }
            .sortedByDescending { it.timestamp }

        // KPI — Total screen time for filtered date
        val totalSecs = filteredSessions.sumOf { it.totalTimeSeconds }
        binding.tvTotalScreenTime.text = formatDuration(totalSecs)

        // Status badge based on hours
        val hours = totalSecs / 3600
        when {
            hours < 1 -> {
                binding.tvUsageStatusPill.text = "Light Use"
                binding.tvUsageStatusPill.setTextColor(ContextCompat.getColor(this, R.color.status_green))
                binding.tvUsageStatusPill.setBackgroundResource(R.drawable.bg_pill_green)
            }
            hours < 2 -> {
                binding.tvUsageStatusPill.text = "Moderate"
                binding.tvUsageStatusPill.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
                binding.tvUsageStatusPill.setBackgroundResource(R.drawable.bg_pill_orange)
            }
            else -> {
                binding.tvUsageStatusPill.text = "Heavy Screen Time"
                binding.tvUsageStatusPill.setTextColor(ContextCompat.getColor(this, R.color.status_red))
                binding.tvUsageStatusPill.setBackgroundResource(R.drawable.bg_pill_red)
            }
        }

        // Live vs Historical view state
        if (!isToday) {
            binding.tvLiveStatus.text = if (localSnapshot != null) "💾 Saved" else "Historical"
            binding.viewLiveDot.visibility = View.GONE
            binding.tvCurrentAppLabel.text = "Summary"
            val topApp = filteredSessions.maxByOrNull { it.totalTimeSeconds }
            binding.tvCurrentApp.text = if (topApp != null) "Top: ${topApp.appName}" else "No activity"
            binding.tvSince.text = "${filteredSessions.size} apps"
        }

        // Update tab titles with counts for this specific date
        updateTabTitles(
            filteredSessions.size,
            filteredCalls.size,
            filteredMessages.size,
            filteredNotifications.size
        )

        // Pass filtered data down to fragments
        appUsageFragment.updateAppSessions(filteredSessions)
        callLogFragment.updateCallLogs(filteredCalls)
        messageFragment.updateMessages(filteredMessages)
        notificationFragment.updateNotifications(filteredNotifications)

        binding.btnRefresh.isEnabled = true
    }

    private fun parseCallsForDate(list: List<Map<*, *>>, dateFilter: String?): List<CallRecord> {
        return list.mapNotNull { map ->
            val timestamp = (map["timestamp"] as? Long) ?: 0L
            val date = map["date"] as? String ?: ""
            val matches = dateFilter == null || date == dateFilter ||
                (timestamp > 0 && dateKeyFmt.format(Date(timestamp)) == dateFilter)
            if (matches) {
                CallRecord(
                    contactName = map["contactName"] as? String ?: "Unknown",
                    phoneNumber = map["phoneNumber"] as? String ?: "",
                    type = map["type"] as? String ?: "",
                    durationSeconds = ((map["durationSeconds"] as? Long) ?: 0L).toInt(),
                    timestamp = timestamp,
                    date = date.ifBlank { if (timestamp > 0) dateKeyFmt.format(Date(timestamp)) else "" },
                    isDeleted = (map["isDeleted"] as? Boolean) ?: false,
                    deletedAt = (map["deletedAt"] as? Long) ?: 0L
                )
            } else null
        }.sortedByDescending { it.timestamp }
    }

    private fun parseMessagesForDate(list: List<Map<*, *>>, dateFilter: String?): List<MessageRecord> {
        return list.mapNotNull { map ->
            val timestamp = (map["timestamp"] as? Long) ?: 0L
            val date = map["date"] as? String ?: ""
            val matches = dateFilter == null || date == dateFilter ||
                (timestamp > 0 && dateKeyFmt.format(Date(timestamp)) == dateFilter)
            if (matches) {
                MessageRecord(
                    contactName = map["contactName"] as? String ?: "Unknown",
                    phoneNumber = map["phoneNumber"] as? String ?: "",
                    type = map["type"] as? String ?: "",
                    messageLength = ((map["messageLength"] as? Long) ?: 0L).toInt(),
                    timestamp = timestamp,
                    date = date.ifBlank { if (timestamp > 0) dateKeyFmt.format(Date(timestamp)) else "" },
                    body = map["body"] as? String ?: "",
                    isDeleted = (map["isDeleted"] as? Boolean) ?: false,
                    deletedAt = (map["deletedAt"] as? Long) ?: 0L
                )
            } else null
        }.sortedByDescending { it.timestamp }
    }

    private fun parseNotificationsForDate(list: List<Map<*, *>>, dateFilter: String?): List<NotificationRecord> {
        return list.mapNotNull { map ->
            val timestamp = (map["timestamp"] as? Long) ?: 0L
            val date = map["date"] as? String ?: ""
            val matches = dateFilter == null || date == dateFilter ||
                (timestamp > 0 && dateKeyFmt.format(Date(timestamp)) == dateFilter)
            if (matches) {
                NotificationRecord(
                    appName = map["appName"] as? String ?: "Unknown",
                    title = map["title"] as? String ?: "",
                    text = map["text"] as? String ?: "",
                    timestamp = timestamp,
                    date = date.ifBlank { if (timestamp > 0) dateKeyFmt.format(Date(timestamp)) else "" },
                    isDeleted = (map["isDeleted"] as? Boolean) ?: false,
                    deletedAt = (map["deletedAt"] as? Long) ?: 0L,
                    note = map["note"] as? String ?: ""
                )
            } else null
        }.sortedByDescending { it.timestamp }
    }

    private fun requestHistoryFromChild(dateKey: String) {
        val fid = familyId ?: return
        val childId = selectedChildId ?: return
        val reqId = "${System.currentTimeMillis()}_${dateKey}"
        pendingHistoryRequestId = reqId

        val requestMap = mapOf(
            "requestId" to reqId,
            "date" to dateKey,
            "requestedAt" to System.currentTimeMillis()
        )
        db.collection("families").document(fid).collection("children").document(childId)
            .update("historyRequest", requestMap)
            .addOnSuccessListener {
                val msg = if (dateKey == "deleted") "Requesting deleted items from child phone..."
                else "Requesting $dateKey from child phone..."
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
            .addOnFailureListener { e ->
                pendingHistoryRequestId = null
                android.widget.Toast.makeText(this, "Request failed: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
            }
    }

    @Suppress("UNCHECKED_CAST")
    private fun handleHistoryResponse(childId: String, resp: Map<*, *>) {
        val dateKey = resp["date"] as? String ?: return
        val status = resp["status"] as? String ?: "empty"

        if (dateKey == "deleted") {
            val rawDeleted = resp["deletedEvents"] as? List<Map<*, *>> ?: emptyList()
            val events = rawDeleted.mapNotNull { m ->
                DeletedEvent(
                    id = m["id"] as? String ?: "",
                    category = m["category"] as? String ?: "",
                    title = m["title"] as? String ?: "Unknown",
                    detail = m["detail"] as? String ?: "",
                    originalTimestamp = (m["originalTimestamp"] as? Long) ?: 0L,
                    deletedAt = (m["deletedAt"] as? Long) ?: 0L,
                    date = m["date"] as? String ?: ""
                )
            }
            showDeletedItemsSheet(events)
            return
        }

        if (status == "empty") {
            android.widget.Toast.makeText(this, "No saved data on child phone for $dateKey", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val rawApps = resp["appSessions"] as? List<Map<*, *>> ?: emptyList()
        val rawCalls = resp["callLogs"] as? List<Map<*, *>> ?: emptyList()
        val rawMsgs = resp["messages"] as? List<Map<*, *>> ?: emptyList()
        val rawNotifs = resp["notifications"] as? List<Map<*, *>> ?: emptyList()

        val apps = rawApps.mapNotNull { map ->
            val rawEntries = map["sessions"] as? List<Map<*, *>> ?: emptyList()
            val entries = rawEntries.map { e ->
                AppSessionEntry(
                    startTime = (e["startTime"] as? Long) ?: 0L,
                    endTime = (e["endTime"] as? Long) ?: 0L,
                    durationSeconds = (e["durationSeconds"] as? Long) ?: 0L
                )
            }
            AppSession(
                appName = map["appName"] as? String ?: return@mapNotNull null,
                packageName = map["packageName"] as? String ?: "",
                totalTimeSeconds = (map["totalTimeSeconds"] as? Long) ?: 0L,
                date = map["date"] as? String ?: dateKey,
                lastUsedTimestamp = (map["lastUsedTimestamp"] as? Long) ?: 0L,
                sessions = entries
            )
        }
        val calls = parseCallsForDate(rawCalls, null)
        val msgs = parseMessagesForDate(rawMsgs, null)
        val notifs = parseNotificationsForDate(rawNotifs, null)

        Thread {
            localHistoryStore.saveDay(childId, dateKey, apps, calls, msgs, notifs)
            runOnUiThread {
                if (!isFinishing) {
                    applyDateFilter()
                    android.widget.Toast.makeText(this, "Fetched & saved $dateKey from child!", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun showDeletedItemsSheet(events: List<DeletedEvent>) {
        val dialog = BottomSheetDialog(this, R.style.BottomSheetDialogTheme)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_deleted_items, null)
        dialog.setContentView(view)

        val rv = view.findViewById<RecyclerView>(R.id.bsRvDeleted)
        val tvEmpty = view.findViewById<TextView>(R.id.bsTvNoDeleted)

        if (events.isEmpty()) {
            rv.visibility = View.GONE
            tvEmpty.visibility = View.VISIBLE
        } else {
            rv.visibility = View.VISIBLE
            tvEmpty.visibility = View.GONE
            rv.layoutManager = LinearLayoutManager(this)
            rv.adapter = DeletedEventsAdapter(events)
        }
        dialog.show()
    }

    inner class DeletedEventsAdapter(private val items: List<DeletedEvent>) :
        RecyclerView.Adapter<DeletedEventsAdapter.VH>() {

        inner class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = TextView(parent.context).apply {
                setPadding(32, 24, 32, 24)
                textSize = 13f
                setTextColor(ContextCompat.getColor(parent.context, R.color.text_primary))
                setBackgroundResource(R.drawable.bg_app_item_ripple)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
            }
            return VH(tv)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val e = items[position]
            val icon = when (e.category) {
                "call" -> "📞 DELETED CALL"
                "sms" -> "💬 DELETED SMS"
                "whatsapp_notification" -> "🔔 DELETED NOTIFICATION"
                else -> "🗑 DELETED"
            }
            val deletedTime = if (e.deletedAt > 0) timeSdf.format(Date(e.deletedAt)) else "--"
            holder.tv.text = "$icon • ${e.date}\n${e.title}\n${e.detail}\nDeleted at: $deletedTime"
        }

        override fun getItemCount() = items.size
    }

    private fun mergeAppSessions(local: List<AppSession>, cloud: List<AppSession>): List<AppSession> {
        if (local.isEmpty()) return cloud
        if (cloud.isEmpty()) return local
        val map = LinkedHashMap<String, AppSession>()
        local.forEach { map[it.packageName] = it }
        for (c in cloud) {
            val prev = map[c.packageName]
            if (prev == null || c.totalTimeSeconds >= prev.totalTimeSeconds || c.lastUsedTimestamp > prev.lastUsedTimestamp) {
                map[c.packageName] = c
            }
        }
        return map.values.sortedByDescending { it.lastUsedTimestamp }
    }

    private fun saveTodayLocally(childId: String) {
        val todayKey = dateKeyFmt.format(Date())
        val apps = rawAppSessions.filter {
            it.date == todayKey || (it.lastUsedTimestamp > 0 && dateKeyFmt.format(Date(it.lastUsedTimestamp)) == todayKey)
        }
        val calls = parseCallsForDate(rawCallLogs, todayKey)
        val msgs = parseMessagesForDate(rawMessages, todayKey)
        val notifs = parseNotificationsForDate(rawNotifications, todayKey)

        Thread {
            localHistoryStore.saveDay(childId, todayKey, apps, calls, msgs, notifs)
            runOnUiThread {
                if (!isFinishing) {
                    android.widget.Toast.makeText(this, "Today's 24h data saved locally!", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun saveAllAvailableLocally(childId: String, showToast: Boolean = true) {
        val apps = rawAppSessions.toList()
        val calls = parseCallsForDate(rawCallLogs, null)
        val msgs = parseMessagesForDate(rawMessages, null)
        val notifs = parseNotificationsForDate(rawNotifications, null)

        Thread {
            val daysSaved = localHistoryStore.saveAllAvailableDays(childId, apps, calls, msgs, notifs)
            if (showToast) {
                runOnUiThread {
                    if (!isFinishing) {
                        val msg = if (daysSaved > 0) "Saved $daysSaved day(s) locally!" else "No data available to save yet"
                        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    private fun showLocalBackupSheet() {
        val childId = selectedChildId
        if (childId.isNullOrBlank()) {
            android.widget.Toast.makeText(this, "Select a child first", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = BottomSheetDialog(this, R.style.BottomSheetDialogTheme)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_local_backup, null)
        dialog.setContentView(view)

        val tvStats = view.findViewById<TextView>(R.id.bsTvBackupStats)
        val switchAuto = view.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.bsSwitchAutoSave)
        val btnFetchChild = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.bsBtnFetchFromChild)
        val btnViewDeleted = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.bsBtnViewDeleted)
        val btnSaveToday = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.bsBtnSaveToday)
        val btnSaveAll = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.bsBtnSaveAll)
        val btnClear = view.findViewById<TextView>(R.id.bsBtnClearHistory)

        btnFetchChild.text = "📥  Fetch $selectedDateKey from Child Phone"
        btnViewDeleted.text = if (childDeletedCount > 0) {
            "🗑  View Deleted Items ($childDeletedCount)"
        } else {
            "🗑  View Deleted Items (Calls / SMS / Alerts)"
        }

        fun refreshStats() {
            val stats = localHistoryStore.getStats(childId)
            val kb = maxOf(1L, stats.totalBytes / 1024L)
            val sizeText = if (stats.totalBytes == 0L) "0 KB" else "$kb KB"
            val childDatesInfo = if (childAvailableDates.isNotEmpty()) {
                " • ${childAvailableDates.size} on child"
            } else ""
            tvStats.text = "${stats.daysCount} day(s) saved locally • $sizeText$childDatesInfo"
        }

        refreshStats()
        switchAuto.isChecked = localHistoryStore.isAutoSaveEnabled
        switchAuto.setOnCheckedChangeListener { _, isChecked ->
            localHistoryStore.isAutoSaveEnabled = isChecked
        }

        btnFetchChild.setOnClickListener {
            dialog.dismiss()
            requestHistoryFromChild(selectedDateKey)
        }

        btnViewDeleted.setOnClickListener {
            dialog.dismiss()
            requestHistoryFromChild("deleted")
        }

        btnSaveToday.setOnClickListener {
            saveTodayLocally(childId)
            handler.postDelayed({ refreshStats() }, 300)
        }

        btnSaveAll.setOnClickListener {
            saveAllAvailableLocally(childId, showToast = true)
            handler.postDelayed({ refreshStats() }, 300)
        }

        btnClear.setOnClickListener {
            localHistoryStore.clearChildHistory(childId)
            refreshStats()
            applyDateFilter()
            android.widget.Toast.makeText(this, "Local history cleared", android.widget.Toast.LENGTH_SHORT).show()
        }

        dialog.show()
    }

    private fun triggerRefresh() {
        val child = selectedChildId ?: return
        binding.btnRefresh.isEnabled = false
        val spinAnim = AnimationUtils.loadAnimation(this, R.anim.rotate_refresh)
        binding.btnRefresh.startAnimation(spinAnim)

        val fid = familyId ?: return
        db.collection("families").document(fid).collection("children").document(child)
            .get()
            .addOnSuccessListener {
                binding.btnRefresh.clearAnimation()
                binding.btnRefresh.isEnabled = true
                applyDateFilter()
            }
            .addOnFailureListener {
                binding.btnRefresh.clearAnimation()
                binding.btnRefresh.isEnabled = true
            }
    }

    private fun updateTabTitles(appCount: Int, callCount: Int, msgCount: Int, notifCount: Int) {
        val tabLayout = binding.tabLayout
        if (tabLayout.tabCount >= 4) {
            tabLayout.getTabAt(0)?.text = "📱 Apps ($appCount)"
            tabLayout.getTabAt(1)?.text = "📞 Calls ($callCount)"
            tabLayout.getTabAt(2)?.text = "💬 Messages ($msgCount)"
            tabLayout.getTabAt(3)?.text = "🔔 Alerts ($notifCount)"
        }
    }

    private fun formatDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        return when {
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m"
            else -> "< 1m"
        }
    }

    /** Shows the frosted liquid-glass bottom sheet with detailed app inspection */
    private fun showAppDetailBottomSheet(app: AppSession) {
        val dialog = BottomSheetDialog(this, R.style.BottomSheetDialogTheme)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_app_detail, null)
        dialog.setContentView(view)

        val allDatesForApp = rawAppSessions.filter { it.packageName == app.packageName }
        val allTimeSecs = allDatesForApp.sumOf { it.totalTimeSeconds }

        // App icon
        val ivIcon = view.findViewById<ImageView>(R.id.bsIvAppIcon)
        try {
            ivIcon.setImageDrawable(packageManager.getApplicationIcon(app.packageName))
        } catch (e: Exception) {
            ivIcon.setImageResource(android.R.drawable.sym_def_app_icon)
        }

        // App Name and package
        view.findViewById<TextView>(R.id.bsTvAppName).text = app.appName
        view.findViewById<TextView>(R.id.bsTvPackageName).text = app.packageName

        // Total time
        view.findViewById<TextView>(R.id.bsTvTotalTime).text = formatDuration(allTimeSecs)

        // Last used timestamp
        val lastUsedText = if (app.lastUsedTimestamp > 0) {
            timeSdf.format(Date(app.lastUsedTimestamp))
        } else "--"
        view.findViewById<TextView>(R.id.bsTvLastUsed).text = lastUsedText

        // Estimated first opened
        val firstOpenedText = if (app.lastUsedTimestamp > 0 && app.totalTimeSeconds > 0) {
            val est = app.lastUsedTimestamp - (app.totalTimeSeconds * 1000)
            val startOfDay = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            timeSdf.format(Date(maxOf(est, startOfDay))) + " (est.)"
        } else "--"
        view.findViewById<TextView>(R.id.bsTvFirstOpened).text = firstOpenedText

        // Status pill
        val timePill = view.findViewById<TextView>(R.id.bsTvTimePill)
        val hours = allTimeSecs / 3600
        when {
            hours < 1 -> {
                timePill.text = "Light use"
                timePill.setTextColor(ContextCompat.getColor(this, R.color.status_green))
                timePill.setBackgroundResource(R.drawable.bg_pill_green)
            }
            hours < 2 -> {
                timePill.text = "Moderate use"
                timePill.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
                timePill.setBackgroundResource(R.drawable.bg_pill_orange)
            }
            else -> {
                timePill.text = "Heavy use"
                timePill.setTextColor(ContextCompat.getColor(this, R.color.status_red))
                timePill.setBackgroundResource(R.drawable.bg_pill_red)
            }
        }

        // Session history RecyclerView
        val rvSessions = view.findViewById<RecyclerView>(R.id.bsRvSessions)
        val tvNoSessions = view.findViewById<TextView>(R.id.bsTvNoSessions)

        if (rvSessions != null) {
            val flatItems = buildSessionList(allDatesForApp)
            if (flatItems.isEmpty()) {
                rvSessions.visibility = View.GONE
                tvNoSessions?.visibility = View.VISIBLE
            } else {
                rvSessions.visibility = View.VISIBLE
                tvNoSessions?.visibility = View.GONE
                rvSessions.layoutManager = LinearLayoutManager(this)
                rvSessions.adapter = SessionHistoryAdapter(flatItems)
            }
        }

        dialog.show()
    }

    private fun buildSessionList(dateEntries: List<AppSession>): List<SessionItem> {
        val list = mutableListOf<SessionItem>()
        for (session in dateEntries) {
            val dateLabel = try {
                val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).parse(session.date)
                SimpleDateFormat("EEEE, MMM d", Locale.getDefault()).format(parsed ?: Date())
            } catch (e: Exception) { session.date }
            val h = session.totalTimeSeconds / 3600
            val m = (session.totalTimeSeconds % 3600) / 60
            val dur = if (h > 0) "${h}h ${m}m" else "${m}m"
            list.add(SessionItem.DateHeader("📅  $dateLabel  •  $dur total"))
            if (session.sessions.isNotEmpty()) {
                for (entry in session.sessions.sortedBy { it.startTime }) {
                    list.add(SessionItem.Entry(entry))
                }
            } else {
                val lastStr = if (session.lastUsedTimestamp > 0) timeSdf.format(Date(session.lastUsedTimestamp)) else "Unknown"
                list.add(SessionItem.Legacy(session.totalTimeSeconds, lastStr))
            }
        }
        return list
    }

    sealed class SessionItem {
        data class DateHeader(val label: String) : SessionItem()
        data class Entry(val entry: AppSessionEntry) : SessionItem()
        data class Legacy(val totalSecs: Long, val lastUsedStr: String) : SessionItem()
    }

    inner class SessionHistoryAdapter(private val items: List<SessionItem>) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        inner class HeaderVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
        inner class EntryVH(view: View) : RecyclerView.ViewHolder(view) {
            val dot: View = view.findViewById(R.id.bsSessionDot)
            val tvRange: TextView = view.findViewById(R.id.bsTvSessionRange)
            val tvDur: TextView = view.findViewById(R.id.bsTvSessionDur)
        }

        override fun getItemViewType(pos: Int) = when (items[pos]) {
            is SessionItem.DateHeader -> 0
            else -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                val tv = TextView(parent.context).apply {
                    setPadding(0, 24, 0, 8)
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(parent.context, R.color.text_secondary))
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                HeaderVH(tv)
            } else {
                val v = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_session_entry_parent, parent, false)
                EntryVH(v)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, pos: Int) {
            val timeFmt = SimpleDateFormat("hh:mm a", Locale.getDefault())
            when (val item = items[pos]) {
                is SessionItem.DateHeader -> (holder as HeaderVH).tv.text = item.label
                is SessionItem.Entry -> {
                    (holder as EntryVH).apply {
                        tvRange.text = "${timeFmt.format(Date(item.entry.startTime))} – ${timeFmt.format(Date(item.entry.endTime))}"
                        val s = item.entry.durationSeconds
                        tvDur.text = if (s >= 3600) "${s / 3600}h ${(s % 3600) / 60}m" else if (s >= 60) "${s / 60}m" else "${s}s"
                    }
                }
                is SessionItem.Legacy -> {
                    (holder as EntryVH).apply {
                        tvRange.text = "Last used at ${item.lastUsedStr}  (legacy data)"
                        val s = item.totalSecs
                        tvDur.text = if (s >= 3600) "${s / 3600}h ${(s % 3600) / 60}m" else if (s >= 60) "${s / 60}m" else "${s}s"
                    }
                }
            }
        }

        override fun getItemCount() = items.size
    }

    override fun onDestroy() {
        super.onDestroy()
        childListenerRegistration?.remove()
        handler.removeCallbacks(liveDotPulseRunnable)
        handler.removeCallbacks(syncCounterRunnable)
        _binding = null
    }
}
